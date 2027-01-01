/**
 * Regression tests for atlas repack invalidation, texture edit collision checks, paint cache keys, and external modifiers.
 */
package io.github.psd2live.core.atlas

import io.github.psd2live.application.WorkspaceFailure
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.atlas.AtlasTilePin
import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.application.atlas.WorkspaceTextureEdits
import io.github.psd2live.application.atlas.WorkspaceTileCollision
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.paint.AssetPaintDab
import io.github.psd2live.core.paint.AssetPaintEngine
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
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasPageSpec
import io.github.psd2live.document.atlas.AtlasRotationMode
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.config
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Focused regression tests for Core Atlas / TextureEdits / External Paint Cache / PreviewBuilder P1 fixes:
 * - P1-7: `AtlasEngine.canReuseSolvedPlan` detects same-AABB hollow cavity edits and triggers AUTO repack.
 * - P1-8: `WorkspaceTextureEdits` throws `WorkspaceTileCollision` (`tile_collides`), validates collisions in `tile()`,
 *   preserves pins when `document.atlas.plan == null`, recomputes free-angle `rotatedOffsetX/Y`, honors `MANUAL`
 *   immutability in `density()`, and honors `byMesh` in `takeOver()`.
 * - P1-9: `PSD2LivePipeline` invalidates `AtlasPage.contentKey` and baked cache on same-size external page paints.
 * - P1-10: `WorkspacePreviewBuilder.prefersDirectScenePipeline` runs `RigModifierPipeline` on `AtlasMode.EXTERNAL`
 *   projects when active modifier instances are present.
 */
class CoreAtlasP1RegressionTest {
	private fun patternedRaster(w: Int, h: Int, seed: Int): LayerRaster {
		val rgba = ByteArray(w * h * 4)
		for (y in 0 until h) {
			for (x in 0 until w) {
				val o = (y * w + x) * 4
				rgba[o] = ((x * 7 + seed * 31 + 40) and 0xFF).toByte()
				rgba[o + 1] = ((y * 5 + seed * 17 + 80) and 0xFF).toByte()
				rgba[o + 2] = (((x + y) * 3 + seed * 53 + 120) and 0xFF).toByte()
				rgba[o + 3] = 255.toByte()
			}
		}
		return LayerRaster(w, h, rgba)
	}

	private fun quadMesh(id: String, assetId: AssetId, layerId: String, w: Float, h: Float, ox: Float = 0f, oy: Float = 0f): ArtMeshNode =
		ArtMeshNode(
			id = id,
			name = id,
			assetId = assetId,
			layerId = layerId,
			restPositions = floatArrayOf(ox, oy, ox + w, oy, ox + w, oy + h, ox, oy + h),
			assetUvs = floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)

	private fun hollowRingMesh(id: String, assetId: AssetId, size: Float, border: Float, fillHole: Boolean): ArtMeshNode {
		val b = border
		val s = size
		val sb = s - b
		val pts = floatArrayOf(
			0f, 0f, s, 0f, s, s, 0f, s,
			b, b, sb, b, sb, sb, b, sb,
		)
		val baseIndices = intArrayOf(
			0, 1, 5, 0, 5, 4,
			1, 2, 6, 1, 6, 5,
			2, 3, 7, 2, 7, 6,
			3, 0, 4, 3, 4, 7,
		)
		val indices = if (fillHole) {
			baseIndices + intArrayOf(4, 5, 6, 4, 6, 7)
		} else {
			baseIndices
		}
		return ArtMeshNode(
			id = id,
			name = id,
			assetId = assetId,
			layerId = id,
			restPositions = pts,
			assetUvs = pts.copyOf(),
			indices = indices,
		)
	}

	private fun twoMeshDocument(mode: AtlasMode = AtlasMode.AUTO, withPlan: Boolean = false, pageSize: Int = 512): WorkspaceDocument {
		val aidA = AssetId("asset_a")
		val aidB = AssetId("asset_b")
		val rA = patternedRaster(64, 64, 1)
		val rB = patternedRaster(64, 64, 2)
		val pool = AssetPool(
			assets = listOf(
				ImageAsset(aidA, "LayerA", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(rA)),
				ImageAsset(aidB, "LayerB", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(rB)),
			),
		)
		val records = listOf(
			SceneLayerRecord(LayerId("layer_a"), aidA, "LayerA", bounds = LayerBounds(0, 0, 64, 64)),
			SceneLayerRecord(LayerId("layer_b"), aidB, "LayerB", bounds = LayerBounds(80, 0, 64, 64)),
		)
		val meshA = quadMesh("mesh_a", aidA, "layer_a", 64f, 64f, ox = 0f, oy = 0f)
		val meshB = quadMesh("mesh_b", aidB, "layer_b", 64f, 64f, ox = 80f, oy = 0f)
		val scene = SceneState(canvasWidth = 256, canvasHeight = 256, layers = records, meshes = listOf(meshA, meshB))
		val config = AtlasPackConfig(
			pageSize = pageSize,
			maxPages = 2,
			safetyMarginPx = 2,
			rotationMode = AtlasRotationMode.NONE,
			compressUniformRegions = false,
		)
		val plan = if (withPlan) {
			AtlasEngine.solve(pool, scene.meshes, config, mode).first
		} else null
		return WorkspaceDocument(
			source = AssetBackedSourceArt(256, 256, pool, records),
			layerVisibility = emptyMap(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty,
			assets = pool,
			scene = scene,
			atlas = AtlasState(mode = mode, config = config, plan = plan),
		)
	}

	private fun externalCmo3Document(modifierStack: kotlinx.serialization.json.JsonObject? = null): Pair<WorkspaceDocument, EncodedPngPixelData> {
		val r = patternedRaster(64, 64, 11)
		val pngBytes = PngCodec.write(RasterImage(r.width, r.height, r.rgba))
		val lazyPx = EncodedPngPixelData(pngBytes, { bytes ->
			val img = PngCodec.read(bytes)
			LayerRaster(img.width, img.height, img.rgba)
		})
		val aid = AssetId("cmo3_page_0")
		val asset = ImageAsset(aid, "Page0", null, AssetKind.BITMAP, AssetOrigin.CMO3_LAYER, lazyPx)
		val pool = AssetPool(assets = listOf(asset))
		val record = SceneLayerRecord(LayerId("ext_layer"), aid, "ExtLayer", bounds = LayerBounds(0, 0, 64, 64))
		// 4-triangle mesh (with an internal center vertex) so mesh.split can cleanly inspect/evaluate it.
		val mesh = ArtMeshNode(
			id = "ext_mesh",
			name = "ExtMesh",
			assetId = aid,
			layerId = "ext_layer",
			restPositions = floatArrayOf(0f, 0f, 64f, 0f, 64f, 64f, 0f, 64f, 32f, 32f),
			assetUvs = floatArrayOf(0f, 0f, 64f, 0f, 64f, 64f, 0f, 64f, 32f, 32f),
			indices = intArrayOf(0, 1, 4, 1, 2, 4, 2, 3, 4, 3, 0, 4),
		)
		val plan = AtlasLayoutPlan(
			mode = AtlasMode.EXTERNAL,
			config = AtlasPackConfig(pageSize = 256),
			fit = 1f,
			pages = listOf(AtlasPageSpec(0, 64, 64)),
			placements = mapOf(
				"ext_page_0" to AtlasIslandPlacement(
					islandId = "ext_page_0",
					assetId = aid,
					meshIds = listOf("ext_mesh"),
					page = 0,
					x = 0,
					y = 0,
					width = 64,
					height = 64,
					sourceX = 0,
					sourceY = 0,
					sourceWidth = 64,
					sourceHeight = 64,
					scaleX = 1f,
					scaleY = 1f,
				),
			),
		)
		val doc = WorkspaceDocument(
			source = AssetBackedSourceArt(64, 64, pool, listOf(record)),
			layerVisibility = emptyMap(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay(modifierStack = modifierStack),
			assets = pool,
			scene = SceneState(canvasWidth = 64, canvasHeight = 64, layers = listOf(record), meshes = listOf(mesh)),
			atlas = AtlasState(mode = AtlasMode.EXTERNAL, config = AtlasPackConfig(pageSize = 256), plan = plan),
		)
		return doc to lazyPx
	}

	@Test
	fun p1_7_autoRepackDetectsSameAabbCavityFillAndPreventsOverlap() {
		val ringId = AssetId("ring")
		val innerId = AssetId("inner")
		val pool = AssetPool(
			assets = listOf(
				ImageAsset(ringId, "Ring", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(patternedRaster(200, 200, 3))),
				ImageAsset(innerId, "Inner", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(patternedRaster(64, 64, 7))),
			),
		)
		val hollowRing = hollowRingMesh("ring", ringId, size = 200f, border = 24f, fillHole = false)
		val innerMesh = quadMesh("inner", innerId, "inner", 64f, 64f)
		val config = AtlasPackConfig(
			pageSize = 256,
			maxPages = 2,
			safetyMarginPx = 2,
			rotationMode = AtlasRotationMode.NONE,
			compressUniformRegions = false,
			allowHollowNesting = true,
		)

		val (planHollow, _) = AtlasEngine.solve(pool, listOf(hollowRing, innerMesh), config, AtlasMode.AUTO)
		val ringP1 = assertNotNull(planHollow.placementForMesh("ring"))
		val innerP1 = assertNotNull(planHollow.placementForMesh("inner"))
		assertEquals(0, ringP1.page)
		assertEquals(0, innerP1.page)
		assertTrue(
			innerP1.x >= ringP1.x + 24 && innerP1.x + innerP1.width <= ringP1.x + ringP1.width - 24 &&
				innerP1.y >= ringP1.y + 24 && innerP1.y + innerP1.height <= ringP1.y + ringP1.height - 24,
			"Expected inner tile ($innerP1) to nest inside hollow ring ($ringP1) initially",
		)

		// Fill the interior cavity with the exact same outer crop AABB [0..200, 0..200]!
		val filledRing = hollowRingMesh("ring", ringId, size = 200f, border = 24f, fillHole = true)

		// 1. Tracked plan from AtlasEngine.solve must NOT be reused when cavity is filled.
		val (planFilled, _) = AtlasEngine.solve(pool, listOf(filledRing, innerMesh), config, AtlasMode.AUTO, existingPlan = planHollow)
		assertNotEquals(planHollow, planFilled, "Filling a hollow cavity with identical AABB must trigger AUTO repack")
		assertNonOverlappingSolid(planFilled.placementForMesh("ring")!!, planFilled.placementForMesh("inner")!!, config.safetyMarginPx)

		// 2. Untracked/deserialized plan copy must ALSO detect the cavity overlap and trigger repack.
		val deserializedHollow = planHollow.copy(notices = planHollow.notices + "deserialized")
		val (planFilledFromDisk, _) = AtlasEngine.solve(
			pool,
			listOf(filledRing, innerMesh),
			config,
			AtlasMode.AUTO,
			existingPlan = deserializedHollow,
		)
		assertNotEquals(deserializedHollow, planFilledFromDisk, "Untracked/deserialized plan must not be reused when cavity is filled")
		assertNonOverlappingSolid(
			planFilledFromDisk.placementForMesh("ring")!!,
			planFilledFromDisk.placementForMesh("inner")!!,
			config.safetyMarginPx,
		)
	}

	private fun assertNonOverlappingSolid(a: AtlasIslandPlacement, b: AtlasIslandPlacement, margin: Int) {
		if (a.page != b.page) return
		val gapX = max(b.x - (a.x + a.width), a.x - (b.x + b.width))
		val gapY = max(b.y - (a.y + a.height), a.y - (b.y + b.height))
		assertTrue(
			max(gapX, gapY) >= 2 * margin,
			"Filled ring ($a) and inner tile ($b) must not overlap (gap=${max(gapX, gapY)}, required >= ${2 * margin})",
		)
	}

	@Test
	fun p1_8ab_tilePinWhenPlanIsNullPreservesPinAndCollisionsThrowTileCollides() = runBlocking {
		val builder = WorkspacePreviewBuilder()
		val autoDocNoPlan = twoMeshDocument(mode = AtlasMode.AUTO, withPlan = false)
		assertNull(autoDocNoPlan.atlas.plan)
		val model0 = builder.build(autoDocNoPlan)

		// 1. Pinning when document.atlas.plan == null must NOT silently drop the pin!
		val pinnedDoc = WorkspaceTextureEdits.apply(
			autoDocNoPlan,
			model0,
			WorkspaceTextureEdit.SetTile("layer_a", AtlasTilePin(0, 200, 200, 0f)),
		)
		assertEquals(AtlasMode.MANUAL, pinnedDoc.atlas.mode)
		val pinnedPlan = assertNotNull(pinnedDoc.atlas.plan, "Pinning when document.atlas.plan is null must materialize the plan")
		val pA = assertNotNull(pinnedPlan.placementForMesh("mesh_a"))
		assertEquals(0, pA.page)
		assertEquals(200, pA.x)
		assertEquals(200, pA.y)
		assertTrue(pinnedPlan.lockedConflicts.isEmpty(), "Clear pin must have zero conflicts: ${pinnedPlan.lockedConflicts}")

		val model1 = builder.build(pinnedDoc, model0)
		WorkspaceTextureEdits.requireKept(autoDocNoPlan, model0, pinnedDoc, model1)

		// 2. Pinning layer_a directly on top of layer_b must populate lockedConflicts and throw WorkspaceTileCollision -> tile_collides!
		val pB = assertNotNull(pinnedPlan.placementForMesh("mesh_b"))
		val overlapDoc = WorkspaceTextureEdits.apply(
			pinnedDoc,
			model1,
			WorkspaceTextureEdit.SetTile("layer_a", AtlasTilePin(pB.page, pB.x, pB.y, 0f)),
		)
		val overlapPlan = assertNotNull(overlapDoc.atlas.plan)
		assertTrue(overlapPlan.lockedConflicts.isNotEmpty(), "Overlapping pin must populate lockedConflicts")
		val overlapModel = builder.build(overlapDoc, model1)
		val collision = assertFailsWith<WorkspaceTileCollision> {
			WorkspaceTextureEdits.requireKept(pinnedDoc, model1, overlapDoc, overlapModel)
		}
		assertTrue("layer_a" in collision.layerIds, "Expected layer_a in colliding layerIds, got ${collision.layerIds}")
		val failure = WorkspaceFailure.from(collision)
		assertEquals("tile_collides", failure.code)
		val failureIds = failure.details.getValue("layer_ids").jsonArray.map { it.jsonPrimitive.content }
		assertTrue("layer_a" in failureIds)

		// 3. Pinning layer_a past the page edge must ALSO throw WorkspaceTileCollision -> tile_collides!
		val outOfBoundsDoc = WorkspaceTextureEdits.apply(
			pinnedDoc,
			model1,
			WorkspaceTextureEdit.SetTile("layer_a", AtlasTilePin(0, 490, 200, 0f)),
		)
		val outOfBoundsModel = builder.build(outOfBoundsDoc, model1)
		val oobCollision = assertFailsWith<WorkspaceTileCollision> {
			WorkspaceTextureEdits.requireKept(pinnedDoc, model1, outOfBoundsDoc, outOfBoundsModel)
		}
		assertTrue("layer_a" in oobCollision.layerIds)
		assertEquals("tile_collides", WorkspaceFailure.from(oobCollision).code)
	}

	@Test
	fun p1_8b_tileFreeAngleRotationRecomputesTightBoundsAndRotatedOffset() = runBlocking {
		val wedgeId = AssetId("asym_wedge")
		val wedgeRaster = patternedRaster(200, 220, 5)
		val pool = AssetPool(
			assets = listOf(ImageAsset(wedgeId, "Wedge", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(wedgeRaster))),
		)
		val pts = floatArrayOf(0f, 20f, 200f, 200f, 140f, 220f)
		val wedgeMesh = ArtMeshNode(
			id = "mesh_wedge",
			name = "Wedge",
			assetId = wedgeId,
			layerId = "layer_wedge",
			restPositions = pts,
			assetUvs = pts.copyOf(),
			indices = intArrayOf(0, 1, 2),
		)
		val rec = SceneLayerRecord(LayerId("layer_wedge"), wedgeId, "Wedge", bounds = LayerBounds(0, 0, 200, 220))
		val config = AtlasPackConfig(pageSize = 512, maxPages = 1, safetyMarginPx = 2, rotationMode = AtlasRotationMode.NONE, compressUniformRegions = false)
		val doc0 = WorkspaceDocument(
			source = AssetBackedSourceArt(256, 256, pool, listOf(rec)),
			layerVisibility = emptyMap(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty,
			assets = pool,
			scene = SceneState(canvasWidth = 256, canvasHeight = 256, layers = listOf(rec), meshes = listOf(wedgeMesh)),
			atlas = AtlasState(mode = AtlasMode.AUTO, config = config),
		)
		val builder = WorkspacePreviewBuilder()
		val model0 = builder.build(doc0)

		// Rotate asymmetric wedge from 0 deg to 45 deg: must recompute non-zero rotatedOffsetX/Y and keep all vertices in box!
		val doc45 = WorkspaceTextureEdits.apply(
			doc0,
			model0,
			WorkspaceTextureEdit.SetTile("layer_wedge", AtlasTilePin(0, 40, 40, rotation = 45f)),
		)
		val p45 = assertNotNull(doc45.atlas.plan?.placementForMesh("mesh_wedge"))
		assertEquals(45f, p45.rotationDeg, 1e-3f)
		assertTrue(
			abs(p45.rotatedOffsetX) > 1f || abs(p45.rotatedOffsetY) > 1f,
			"Asymmetric wedge rotated 45 deg must compute non-zero rotatedOffset (got ${p45.rotatedOffsetX}, ${p45.rotatedOffsetY})",
		)
		val pt = FloatArray(2)
		for (v in 0 until wedgeMesh.vertexCount) {
			p45.assetPixelToPagePixel(wedgeMesh.assetUvs[v * 2], wedgeMesh.assetUvs[v * 2 + 1], pt)
			assertTrue(
				pt[0] >= p45.x - 1e-2f && pt[0] <= p45.x + p45.width + 1e-2f &&
					pt[1] >= p45.y - 1e-2f && pt[1] <= p45.y + p45.height + 1e-2f,
				"Projected vertex $v (${pt[0]}, ${pt[1]}) clipped outside [${p45.x}..${p45.x + p45.width}, ${p45.y}..${p45.y + p45.height}]",
			)
		}

		// Rotating again to -30 deg must recompute new offsets (not reuse 45 deg offsets), and 0 deg resets offsets to 0.
		val model45 = builder.build(doc45, model0)
		val docNeg30 = WorkspaceTextureEdits.apply(
			doc45,
			model45,
			WorkspaceTextureEdit.SetTile("layer_wedge", AtlasTilePin(0, 40, 40, rotation = -30f)),
		)
		val pNeg30 = assertNotNull(docNeg30.atlas.plan?.placementForMesh("mesh_wedge"))
		assertTrue(
			abs(pNeg30.rotatedOffsetX - p45.rotatedOffsetX) > 1f || abs(pNeg30.rotatedOffsetY - p45.rotatedOffsetY) > 1f,
			"Changing free angle from 45 to -30 must recompute rotatedOffset instead of reusing stale values",
		)

		val doc0Again = WorkspaceTextureEdits.apply(
			docNeg30,
			model45,
			WorkspaceTextureEdit.SetTile("layer_wedge", AtlasTilePin(0, 40, 40, rotation = 0f)),
		)
		val p0 = assertNotNull(doc0Again.atlas.plan?.placementForMesh("mesh_wedge"))
		assertEquals(0f, p0.rotatedOffsetX, 0f)
		assertEquals(0f, p0.rotatedOffsetY, 0f)
	}

	@Test
	fun p1_8c_manualDensityKeepsTopLeftAndUnrelatedTilesImmutableAndRefusesCollision() = runBlocking {
		val builder = WorkspacePreviewBuilder()
		val base = twoMeshDocument(mode = AtlasMode.MANUAL, withPlan = true)
		val basePlan = assertNotNull(base.atlas.plan)
		val placedA = basePlan.placementForMesh("mesh_a")!!.copy(page = 0, x = 8, y = 8)
		val placedB = basePlan.placementForMesh("mesh_b")!!.copy(page = 0, x = 100, y = 8)
		val manualPlan = basePlan.copy(
			mode = AtlasMode.MANUAL,
			placements = mapOf(placedA.islandId to placedA, placedB.islandId to placedB),
			lockedConflicts = emptyList(),
		)
		val doc0 = base.withAtlas(base.atlas.copy(mode = AtlasMode.MANUAL, plan = manualPlan))
		val model0 = builder.build(doc0)

		// 1. Safe in-place density increase (64 -> 80px at x=8, right edge 88 <= 100 - 4): keeps BOTH tiles at exact spots!
		val safeDoc = WorkspaceTextureEdits.apply(
			doc0,
			model0,
			WorkspaceTextureEdit.SetPixelDensity(listOf("layer_a"), density = 1.25f, lock = true),
		)
		val safePlan = assertNotNull(safeDoc.atlas.plan)
		val safeA = assertNotNull(safePlan.placementForMesh("mesh_a"))
		val safeB = assertNotNull(safePlan.placementForMesh("mesh_b"))
		assertEquals(8, safeA.x, "MANUAL density change must keep target tile X")
		assertEquals(8, safeA.y, "MANUAL density change must keep target tile Y")
		assertEquals(80, safeA.width)
		assertEquals(80, safeA.height)
		assertEquals(100, safeB.x, "MANUAL density change must never relocate unrelated tile B")
		assertEquals(8, safeB.y, "MANUAL density change must never relocate unrelated tile B")
		assertTrue(safePlan.lockedConflicts.isEmpty())
		val safeModel = builder.build(safeDoc, model0)
		WorkspaceTextureEdits.requireKept(doc0, model0, safeDoc, safeModel)

		// 2. Colliding density increase (64 -> 128px at x=8, right edge 136 overlaps tile B at x=100): must NOT relocate, must fail with tile_collides!
		val collideDoc = WorkspaceTextureEdits.apply(
			doc0,
			model0,
			WorkspaceTextureEdit.SetPixelDensity(listOf("layer_a"), density = 2.0f, lock = true),
		)
		val collidePlan = assertNotNull(collideDoc.atlas.plan)
		assertEquals(8, collidePlan.placementForMesh("mesh_a")!!.x, "Colliding MANUAL density must not silently relocate tile A")
		assertEquals(100, collidePlan.placementForMesh("mesh_b")!!.x, "Colliding MANUAL density must not relocate tile B")
		assertTrue(collidePlan.lockedConflicts.isNotEmpty(), "Colliding MANUAL density must record lockedConflicts")
		val collideModel = builder.build(collideDoc, model0)
		val ex = assertFailsWith<WorkspaceTileCollision> {
			WorkspaceTextureEdits.requireKept(doc0, model0, collideDoc, collideModel)
		}
		assertTrue("layer_a" in ex.layerIds)
		assertEquals("tile_collides", WorkspaceFailure.from(ex).code)
	}

	@Test
	fun p1_8d_takeOverHonorsByMeshForRectAndMeshShapes() = runBlocking {
		val (extDoc, _) = externalCmo3Document()
		val model0 = WorkspacePreviewBuilder().build(extDoc)

		val rectManual = WorkspaceTextureEdits.apply(
			extDoc,
			model0,
			WorkspaceTextureEdit.TakeOver(auto = false, byMesh = false),
		)
		assertEquals(AtlasMode.MANUAL, rectManual.atlas.mode)
		val rectPlan = assertNotNull(rectManual.atlas.plan)
		assertTrue(rectPlan.placements.values.isNotEmpty())
		assertTrue(rectPlan.placements.values.none { it.shaped }, "TakeOver(byMesh=false) must pack with shaped=false")

		val meshManual = WorkspaceTextureEdits.apply(
			rectManual,
			model0,
			WorkspaceTextureEdit.TakeOver(auto = false, byMesh = true),
		)
		val meshPlan = assertNotNull(meshManual.atlas.plan)
		assertTrue(meshPlan.placements.values.all { it.shaped }, "TakeOver(byMesh=true) must pack with shaped=true")

		val rectAuto = WorkspaceTextureEdits.apply(
			extDoc,
			model0,
			WorkspaceTextureEdit.TakeOver(auto = true, byMesh = false),
		)
		assertEquals(AtlasMode.AUTO, rectAuto.atlas.mode)
		assertTrue(rectAuto.atlas.plan!!.placements.values.none { it.shaped }, "TakeOver(auto=true, byMesh=false) must honor byMesh=false")
	}

	@Test
	fun p1_9_externalPageContentKeyAndCacheInvalidateAfterSameSizePaintStrokes() {
		val (doc0, _) = externalCmo3Document()
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }

		val p0 = pipeline.buildPreviewFromScene(doc0.assets, doc0.scene, doc0.atlas, doc0.rigEdits, doc0.config()).first
		val key0 = p0.atlas.pages[0].contentKey
		assertTrue(key0.startsWith("external:"))

		// Paint stroke #1 (same 64x64 dimensions -> converts asset from EncodedPngPixelData to DirectRasterPixelData).
		val backed0 = doc0.source as AssetBackedSourceArt
		val paint1 = AssetPaintEngine.paintAsset(
			assets = doc0.assets,
			source = backed0,
			scene = doc0.scene,
			assetId = AssetId("cmo3_page_0"),
			dabs = listOf(AssetPaintDab(32f, 32f, radius = 4f, r = 240, g = 20, b = 30, a = 255)),
			targetLayerId = "ext_layer",
			targetMeshId = "ext_mesh",
		)
		assertNull(paint1.expansion, "Stroke inside 64x64 external page must keep exact same dimensions")
		assertNull(paint1.assets.require(AssetId("cmo3_page_0")).pixels.encodedPngOrNull())
		val doc1 = doc0.withAssets(paint1.assets).withScene(paint1.scene).copy(source = paint1.source)
		val p1 = pipeline.buildPreviewFromScene(doc1.assets, doc1.scene, doc1.atlas, doc1.rigEdits, doc1.config()).first
		val key1 = p1.atlas.pages[0].contentKey
		assertNotEquals(key0, key1, "First paint stroke on EXTERNAL page must invalidate AtlasPage.contentKey")

		// Paint stroke #2 (different RGB at exact same 64x64 dimensions on already-decoded DirectRasterPixelData).
		val paint2 = AssetPaintEngine.paintAsset(
			assets = doc1.assets,
			source = paint1.source,
			scene = doc1.scene,
			assetId = AssetId("cmo3_page_0"),
			dabs = listOf(AssetPaintDab(32f, 32f, radius = 4f, r = 10, g = 230, b = 40, a = 255)),
			targetLayerId = "ext_layer",
			targetMeshId = "ext_mesh",
		)
		assertNull(paint2.expansion)
		val doc2 = doc1.withAssets(paint2.assets).withScene(paint2.scene).copy(source = paint2.source)
		val p2 = pipeline.buildPreviewFromScene(doc2.assets, doc2.scene, doc2.atlas, doc2.rigEdits, doc2.config()).first
		val key2 = p2.atlas.pages[0].contentKey

		assertNotEquals(key1, key2, "Second same-size paint stroke on EXTERNAL page must produce a distinct contentKey")
		assertNotSame(p1.atlas.pages[0], p2.atlas.pages[0], "Baked page cache must not return stale AtlasPage after same-size paint")
		val rgb = p2.atlas.pages[0].image.getRGB(32, 32)
		val g = (rgb ushr 8) and 0xFF
		assertTrue(g > 200, "Painted pixel at (32,32) must reflect stroke #2 green channel (got g=$g)")
	}

	@Test
	fun p1_10_externalCmo3ProjectWithActiveModifiersRunsModifierPipeline() = runBlocking {
		// 1. Without active modifier instances, EXTERNAL project stays on fast direct scene path (0 lazy PNG decodes).
		val (plainDoc, plainLazyPx) = externalCmo3Document(modifierStack = RigModifierStack().toJson())
		val plainModel = WorkspacePreviewBuilder().build(plainDoc)
		assertNull(plainModel.rig.modifierReport, "Empty modifier stack on EXTERNAL project should keep direct scene fast path")
		assertFalse(plainLazyPx.hasDecodedRaster, "Direct scene path on EXTERNAL project must decode 0 lazy PNG pages")

		// 2. With an active modifier instance on an EXTERNAL CMO3 project, WorkspacePreviewBuilder MUST run RigModifierPipeline!
		val instance = RigModifierInstance(
			id = "ext-split",
			type = "mesh.split",
			version = 1,
			targets = listOf(ModifierTarget("mesh", "ext_mesh")),
		)
		val (modDoc, _) = externalCmo3Document(modifierStack = RigModifierStack(listOf(instance)).toJson())
		assertEquals(AtlasMode.EXTERNAL, modDoc.atlas.mode)

		val observedPlans = ArrayList<io.github.psd2live.application.WorkspaceBuildPlan>()
		val modModel = WorkspacePreviewBuilder(observeBuildPlan = observedPlans::add).build(modDoc)

		assertTrue(observedPlans.isNotEmpty(), "EXTERNAL CMO3 with active modifiers must enter the modifier build pipeline")
		val report = assertNotNull(modModel.rig.modifierReport, "EXTERNAL CMO3 with active modifiers must produce modifierReport")
		val entries = report["entries"]?.jsonArray.orEmpty()
		assertTrue(
			entries.any { it.jsonObject.getValue("id").jsonPrimitive.content == "ext-split" },
			"Expected active modifier 'ext-split' to be evaluated in modifierReport: $entries",
		)
		assertNotNull(modModel.rig.modifierOutput, "EXTERNAL CMO3 with active modifiers must produce modifierOutput")
	}
}
