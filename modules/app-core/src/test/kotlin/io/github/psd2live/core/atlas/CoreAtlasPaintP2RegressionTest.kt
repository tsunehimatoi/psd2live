/**
 * Regression tests for atlas packing bounds, asset pixel shrinking, drawable overflow detection,
 * texture edit cancellation/baseline packing, and settings-to-atlas-config synchronization.
 */
package io.github.psd2live.core.atlas

import io.github.psd2live.application.WorkspaceDocumentEdits
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceGenerationCommands
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceRuntime
import io.github.psd2live.application.atlas.AtlasTilePin
import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.application.atlas.WorkspaceTextureEdits
import io.github.psd2live.core.AtlasPage
import io.github.psd2live.core.AtlasPlacement
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.paint.AssetPaintEngine
import io.github.psd2live.core.paint.PaintReferenceRect
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.asset.SceneLayerRecord
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandOverride
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasRotationMode
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.SceneReferenceNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.rig.model.AtlasTile
import io.github.psd2live.rig.model.AtlasTileId
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.PuppetAtlas
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.WarpLatticeForm
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.awt.image.BufferedImage
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Focused regression tests for Core / Atlas / Paint P2 fixes:
 * - P2-1: HollowBitmaskPacker OOB placement in manual repack & packFallbackUnbounded, stale SOLID_COLLAPSED assetId,
 *         and UvIslandExtractor honoring `locked` on SOLID_COLLAPSED islands across meshId/layerId/islandId overrides.
 * - P2-2: AssetPaintEngine.replaceAssetPixels shrinking an asset (`preserveCanvasRect = false`) shrinks canvas rect
 *         and remaps/clamps `assetUvs` consistently instead of leaving UVs out of bounds.
 * - P2-3: SceneStateMapper.meshNodeOf & AssetPaintEngine.detectDrawableOverflow accurate bounds on deformer-parented,
 *         collapsed, shared, and modifier drawables.
 * - P2-4: WorkspaceTextureEdits checkCancelled propagation, budget() preserving cellSizePx, and partial pack()
 *         materializing baseline placements when `document.atlas.plan == null`.
 * - P2-5: WorkspaceDocumentEdits.settings() syncing `document.atlas.config`.
 */
class CoreAtlasPaintP2RegressionTest {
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

	private fun solidRaster(w: Int, h: Int, r: Int, g: Int, b: Int, a: Int = 255): LayerRaster {
		val rgba = ByteArray(w * h * 4)
		for (i in 0 until w * h) {
			val o = i * 4
			rgba[o] = r.toByte()
			rgba[o + 1] = g.toByte()
			rgba[o + 2] = b.toByte()
			rgba[o + 3] = a.toByte()
		}
		return LayerRaster(w, h, rgba)
	}

	private fun quadMesh(id: String, assetId: AssetId, layerId: String?, w: Float, h: Float, ox: Float = 0f, oy: Float = 0f): ArtMeshNode =
		ArtMeshNode(
			id = id,
			name = id,
			assetId = assetId,
			layerId = layerId,
			restPositions = floatArrayOf(ox, oy, ox + w, oy, ox + w, oy + h, ox, oy + h),
			assetUvs = floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)

	private fun multiMeshDocument(
		mode: AtlasMode = AtlasMode.AUTO,
		withPlan: Boolean = false,
		config: AtlasPackConfig = AtlasPackConfig(
			pageSize = 512,
			maxPages = 2,
			safetyMarginPx = 2,
			rotationMode = AtlasRotationMode.NONE,
			compressUniformRegions = false,
		),
	): WorkspaceDocument {
		val ids = listOf("a", "b", "c")
		val assets = ids.mapIndexed { idx, s ->
			ImageAsset(
				AssetId("asset_$s"),
				"Layer$s",
				null,
				AssetKind.BITMAP,
				AssetOrigin.PSD_LAYER,
				DirectRasterPixelData(patternedRaster(64, 64, idx + 1)),
			)
		}
		val pool = AssetPool(assets = assets)
		val records = ids.mapIndexed { idx, s ->
			SceneLayerRecord(LayerId("layer_$s"), AssetId("asset_$s"), "Layer$s", bounds = LayerBounds(idx * 70, 0, 64, 64))
		}
		val meshes = ids.mapIndexed { idx, s ->
			quadMesh("mesh_$s", AssetId("asset_$s"), "layer_$s", 64f, 64f, ox = idx * 70f, oy = 0f)
		}
		val scene = SceneState(canvasWidth = 256, canvasHeight = 256, layers = records, meshes = meshes)
		val plan = if (withPlan) AtlasEngine.solve(pool, meshes, config, mode).first else null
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

	private fun assertPlacementInBounds(p: AtlasIslandPlacement, pageSize: Int, safetyMarginPx: Int) {
		assertTrue(p.x >= 0 && p.y >= 0, "Placement ${p.islandId} has negative origin (${p.x}, ${p.y})")
		assertTrue(
			p.x + p.width <= pageSize && p.y + p.height <= pageSize,
			"Placement ${p.islandId} overflows pageSize=$pageSize: x=${p.x}, y=${p.y}, w=${p.width}, h=${p.height}",
		)
		assertTrue(
			p.x + p.width + safetyMarginPx <= pageSize && p.y + p.height + safetyMarginPx <= pageSize,
			"Placement ${p.islandId} plus safetyMarginPx=$safetyMarginPx overflows pageSize=$pageSize: $p",
		)
	}

	@Test
	fun p2_1a_packFallbackUnboundedRespectsCellMarginAndRotatedBounds() {
		val aidBig = AssetId("big")
		val aidDiag = AssetId("diag")
		val aidLocked = AssetId("locked_edge")
		val pool = AssetPool(
			assets = listOf(
				ImageAsset(aidBig, "Big", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(patternedRaster(400, 400, 1))),
				ImageAsset(aidDiag, "Diag", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(patternedRaster(254, 180, 2))),
				ImageAsset(aidLocked, "Locked", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(patternedRaster(254, 254, 3))),
			),
		)
		// Asymmetric diagonal triangle whose rotated OBB angles can have wider span than unrotated bounds.
		val diagPts = floatArrayOf(0f, 10f, 254f, 0f, 210f, 180f)
		val meshes = listOf(
			quadMesh("big", aidBig, "big", 400f, 400f),
			ArtMeshNode("diag", "diag", aidDiag, "diag", diagPts, diagPts.copyOf(), intArrayOf(0, 1, 2)),
			quadMesh("locked_edge", aidLocked, "locked_edge", 254f, 254f),
		)
		// safetyMarginPx=1 with cellSizePx=4 -> marginCells*cell=4 whereas 2*safetyMarginPx=2; maxPages=1 forces fallback!
		val config = AtlasPackConfig(
			pageSize = 256,
			maxPages = 1,
			safetyMarginPx = 1,
			rotationMode = AtlasRotationMode.FREE_ANGLE,
			compressUniformRegions = false,
			cellSizePx = 4,
		)
		val overrides = mapOf(
			"big" to AtlasIslandOverride(locked = true),
			"locked_edge" to AtlasIslandOverride(locked = true),
		)
		val (plan, _) = AtlasEngine.solve(pool, meshes, config, AtlasMode.AUTO, overrides = overrides)

		assertEquals(3, plan.placements.size)
		for (p in plan.placements.values) {
			assertPlacementInBounds(p, config.pageSize, config.safetyMarginPx)
		}
		assertTrue(
			plan.lockedConflicts.any { it.islandId == "big" } && plan.lockedConflicts.any { it.islandId == "locked_edge" },
			"Oversized locked islands clamped in fallback should record lock conflicts: ${plan.lockedConflicts}",
		)
	}

	@Test
	fun p2_1b_manualRepackMovingIslandsStayInBounds() {
		val aidFixed = AssetId("fixed")
		val aidOversized = AssetId("oversized")
		val pool = AssetPool(
			assets = listOf(
				ImageAsset(aidFixed, "Fixed", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(patternedRaster(64, 64, 4))),
				ImageAsset(aidOversized, "Oversized", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(patternedRaster(254, 254, 5))),
			),
		)
		val meshFixed = quadMesh("fixed", aidFixed, "fixed", 64f, 64f)
		val meshOversized = quadMesh("oversized", aidOversized, "oversized", 254f, 254f)
		val config = AtlasPackConfig(
			pageSize = 256,
			maxPages = 4,
			safetyMarginPx = 1,
			rotationMode = AtlasRotationMode.FREE_ANGLE,
			compressUniformRegions = false,
			cellSizePx = 4,
		)
		val (initialPlan, _) = AtlasEngine.solve(pool, listOf(meshFixed), config, AtlasMode.MANUAL)
		val fixedBefore = assertNotNull(initialPlan.placementForMesh("fixed"))

		// Add oversized moving island in MANUAL mode (previously placed at x=4, width=254 -> 258 > 256 OOB!).
		val (manualPlan, _) = AtlasEngine.solve(
			assets = pool,
			meshes = listOf(meshFixed, meshOversized),
			config = config,
			mode = AtlasMode.MANUAL,
			existingPlan = initialPlan,
		)
		assertEquals(fixedBefore.x, manualPlan.placementForMesh("fixed")!!.x)
		assertEquals(fixedBefore.y, manualPlan.placementForMesh("fixed")!!.y)
		val moved = assertNotNull(manualPlan.placementForMesh("oversized"))
		assertPlacementInBounds(moved, config.pageSize, config.safetyMarginPx)
	}

	@Test
	fun p2_1c_solidCollapsedHonorsLockedOverridesAndAvoidsStaleAssetIdInManual() {
		val aid1 = AssetId("solid_asset_1")
		val aid2 = AssetId("solid_asset_2")
		val red = solidRaster(64, 64, 200, 40, 60, 255)
		val pool = AssetPool(
			assets = listOf(
				ImageAsset(aid1, "S1", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(red)),
				ImageAsset(aid2, "S2", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(red)),
			),
		)
		val m1 = quadMesh("mesh_s1", aid1, "layer_s1", 64f, 64f)
		val m2 = quadMesh("mesh_s2", aid2, "layer_s2", 64f, 64f)
		val config = AtlasPackConfig(pageSize = 256, maxPages = 2, safetyMarginPx = 2, compressUniformRegions = true)

		// 1. UvIslandExtractor honors locked when keyed by meshId, layerId, or collapsed islandId.
		val byMeshId = UvIslandExtractor.extractFromMeshes(pool, listOf(m1, m2), config, overrides = mapOf("mesh_s2" to AtlasIslandOverride(locked = true)))
		val solidByMesh = byMeshId.single { it.kind == AtlasIslandKind.SOLID_COLLAPSED }
		assertTrue(solidByMesh.locked, "SOLID_COLLAPSED should honor locked override keyed by meshId")

		val byLayerId = UvIslandExtractor.extractFromMeshes(pool, listOf(m1, m2), config, overrides = mapOf("layer_s2" to AtlasIslandOverride(locked = true)))
		assertTrue(byLayerId.single { it.kind == AtlasIslandKind.SOLID_COLLAPSED }.locked, "SOLID_COLLAPSED should honor locked override keyed by layerId")

		val byIslandId = UvIslandExtractor.extractFromMeshes(pool, listOf(m1, m2), config, overrides = mapOf(solidByMesh.id to AtlasIslandOverride(locked = true)))
		assertTrue(byIslandId.single { it.kind == AtlasIslandKind.SOLID_COLLAPSED }.locked, "SOLID_COLLAPSED should honor locked override keyed by islandId")

		// 2. Manual repack after deleting mesh_s1 must NOT keep stale prev.assetId (solid_asset_1) on surviving SOLID_COLLAPSED!
		val (planBoth, _) = AtlasEngine.solve(pool, listOf(m1, m2), config, AtlasMode.MANUAL)
		val pBoth = assertNotNull(planBoth.placements[solidByMesh.id])
		assertEquals(aid1, pBoth.assetId)

		val poolOnly2 = AssetPool(assets = listOf(pool.require(aid2)))
		val (planAfterDelete, _) = AtlasEngine.solve(poolOnly2, listOf(m2), config, AtlasMode.MANUAL, existingPlan = planBoth)
		val pSurviving = assertNotNull(planAfterDelete.placements[solidByMesh.id])
		assertEquals(pBoth.x, pSurviving.x)
		assertEquals(pBoth.y, pSurviving.y)
		assertEquals(aid2, pSurviving.assetId, "Surviving SOLID_COLLAPSED placement must update assetId instead of keeping stale prev.assetId")
		assertEquals(listOf("mesh_s2"), pSurviving.meshIds)
	}

	@Test
	fun p2_2_replaceAssetPixelsShrinkShrinksCanvasRectAndRemapsClampsUvs() {
		val aid = AssetId("shrink_asset")
		val beforeRaster = patternedRaster(100, 100, 9)
		val initialRect = LayerCanvasRect(10f, 20f, 100f, 100f)
		val pool = AssetPool(
			assets = listOf(
				ImageAsset(
					aid,
					"Shrink",
					null,
					AssetKind.BITMAP,
					AssetOrigin.PSD_LAYER,
					DirectRasterPixelData(beforeRaster),
					defaultPlacement = initialRect,
				),
			),
		)
		val record = SceneLayerRecord(LayerId("layer_s"), aid, "Shrink", bounds = LayerBounds(10, 20, 100, 100))
		// 5-vertex mesh: 4 corners [0..100] + interior vertex at asset pixel (35, 25) -> canvas (45, 45).
		val mesh = ArtMeshNode(
			id = "mesh_s",
			name = "Shrink",
			assetId = aid,
			layerId = "layer_s",
			restPositions = floatArrayOf(10f, 20f, 110f, 20f, 110f, 120f, 10f, 120f, 45f, 45f),
			assetUvs = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f, 35f, 25f),
			indices = intArrayOf(0, 1, 4, 1, 2, 4, 2, 3, 4, 3, 0, 4),
		)
		val sceneRef = SceneReferenceNode(id = "ref_scene", assetId = aid, rect = initialRect, rotation = 0f)
		val scene = SceneState(canvasWidth = 256, canvasHeight = 256, layers = listOf(record), meshes = listOf(mesh), references = listOf(sceneRef))
		val source = AssetBackedSourceArt(256, 256, pool, listOf(record))
		val extRef = PaintReferenceRect("ref_ext", aid, initialRect, rotationDeg = 90f)

		// 1. Shrink from 100x100 -> 60x50 with padLeft=0, padTop=0, preserveCanvasRect=false.
		val shrunkRaster = patternedRaster(60, 50, 10)
		val res1 = AssetPaintEngine.replaceAssetPixels(
			assets = pool,
			source = source,
			scene = scene,
			assetId = aid,
			replacement = shrunkRaster,
			fullReplace = true,
			padLeft = 0,
			padTop = 0,
			references = listOf(extRef),
			preserveCanvasRect = false,
		)
		val exp1 = assertNotNull(res1.expansion)
		assertEquals(-40, exp1.padRight)
		assertEquals(-50, exp1.padBottom)
		assertEquals(60, exp1.newWidth)
		assertEquals(50, exp1.newHeight)

		val rec1 = res1.source.records.single()
		assertEquals(LayerBounds(10, 20, 60, 50), rec1.bounds)
		assertEquals(LayerCanvasRect(10f, 20f, 60f, 50f), res1.assets.require(aid).defaultPlacement)
		assertEquals(LayerCanvasRect(10f, 20f, 60f, 50f), res1.scene.references.single().rect)
		assertEquals(60f, res1.updatedReferenceRects.getValue("ref_ext").width, 1e-3f)
		assertEquals(50f, res1.updatedReferenceRects.getValue("ref_ext").height, 1e-3f)

		val uvs1 = res1.scene.requireMesh("mesh_s").assetUvs
		for (i in uvs1.indices step 2) {
			assertTrue(uvs1[i] in 0f..60f, "Shrunk u[${i / 2}]=${uvs1[i]} out of bounds [0..60]")
			assertTrue(uvs1[i + 1] in 0f..50f, "Shrunk v[${i / 2}]=${uvs1[i + 1]} out of bounds [0..50]")
		}
		// Interior vertex keeps exact (35, 25) so canvas (10+35, 20+25) = (45, 45) remains visually aligned!
		assertEquals(35f, uvs1[8], 1e-4f)
		assertEquals(25f, uvs1[9], 1e-4f)
		// Outer corner (100, 100) clamped cleanly to (60, 50).
		assertEquals(60f, uvs1[4], 1e-4f)
		assertEquals(50f, uvs1[5], 1e-4f)

		// 2. Shrink with positive left/top pad (padLeft=10, padTop=5) and smaller final size 60x50:
		val res2 = AssetPaintEngine.replaceAssetPixels(
			assets = pool,
			source = source,
			scene = scene,
			assetId = aid,
			replacement = shrunkRaster,
			fullReplace = true,
			padLeft = 10,
			padTop = 5,
			preserveCanvasRect = false,
		)
		val rec2 = res2.source.records.single()
		assertEquals(LayerBounds(0, 15, 60, 50), rec2.bounds)
		val uvs2 = res2.scene.requireMesh("mesh_s").assetUvs
		for (i in uvs2.indices step 2) {
			assertTrue(uvs2[i] in 0f..60f, "Shifted+shrunk u=${uvs2[i]} out of [0..60]")
			assertTrue(uvs2[i + 1] in 0f..50f, "Shifted+shrunk v=${uvs2[i + 1]} out of [0..50]")
		}
		// Interior vertex (35, 25) shifted by (+10, +5) -> (45, 30); at rect (0, 15) maps to canvas (45, 45)!
		assertEquals(45f, uvs2[8], 1e-4f)
		assertEquals(30f, uvs2[9], 1e-4f)
	}

	@Test
	fun p2_3a_meshNodeOfAndDetectOverflowAccurateOnDeformerParentedAndCollapsedDrawables() {
		val aid = AssetId("def_asset")
		val raster = solidRaster(100, 100, 220, 60, 60, 255)
		val pool = AssetPool(
			assets = listOf(ImageAsset(aid, "DefLayer", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(raster))),
		)
		val rec = SceneLayerRecord(LayerId("layer_def"), aid, "DefLayer", bounds = LayerBounds(200, 300, 100, 100))
		val source = AssetBackedSourceArt(512, 512, pool, listOf(rec))

		// Warp deformer spanning canvas [200..300, 300..400].
		val warpId = DeformerId("warp_parent")
		val warp = Deformer.Warp(
			id = warpId,
			name = "WarpParent",
			parent = null,
			partId = null,
			rows = 1,
			columns = 1,
			isQuadTransform = false,
			geometryGrid = KeyformGrid(
				axes = emptyList(),
				cells = listOf(
					KeyformCell(
						IntArray(0),
						WarpLatticeForm(floatArrayOf(200f, 300f, 300f, 300f, 200f, 400f, 300f, 400f)),
					),
				),
			),
		)

		// Drawable in warp-local normalized [0..0.6, 0..1.0] -> canvas [200..260, 300..400], leaving [60..100, 0..100] as overflow!
		// Collapsed solid swatch with constant UV (no spread) forces fallback through canvasPositions -> LayerSpace.
		val drawableCollapsed = Drawable(
			id = DrawableId("mesh_def"),
			name = "DefMesh",
			mesh = DrawableMesh(
				positions = floatArrayOf(0f, 0f, 0.6f, 0f, 0.6f, 1f, 0f, 1f),
				uvs = floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f),
				indices = intArrayOf(0, 1, 2, 0, 2, 3),
			),
			parentDeformerId = warpId,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			geometryGrid = null,
		)
		val puppet = PuppetModel(
			parameters = emptyList(),
			parts = emptyList(),
			deformers = listOf(warp),
			drawables = listOf(drawableCollapsed),
			rootChildren = emptyList(),
			rootPartId = null,
			canvasWidth = 512f,
			canvasHeight = 512f,
		)
		val rig = BuiltRig(
			puppet = puppet,
			pageByDrawableId = mapOf("mesh_def" to 0),
			sourceBoundsByDrawableId = emptyMap(),
			layerIdByDrawableId = mapOf("mesh_def" to "layer_def"),
			faceCenterX = 256f,
			faceCenterY = 256f,
			faceRadiusX = 128f,
			faceRadiusY = 128f,
			warnings = emptyList(),
		)
		val dummyPage = AtlasPage(BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB))
		val atlas = PackedAtlas(
			pages = listOf(dummyPage),
			placementByLayerId = mapOf(
				"layer_def" to AtlasPlacement(
					page = 0, x = 10, y = 10, width = 5, height = 5,
					sourceWidth = 5, sourceHeight = 5, collapsed = true,
				),
			),
		)

		val overflow = assertNotNull(
			AssetPaintEngine.detectDrawableOverflow(drawableCollapsed, rig, source, pool, atlas),
			"Deformer-parented collapsed drawable covering [0..60] of [0..100] must detect overflow [60..100]",
		)
		assertEquals(60, overflow.assetMinX)
		assertEquals(0, overflow.assetMinY)
		assertEquals(100, overflow.assetMaxX)
		assertEquals(100, overflow.assetMaxY)
		assertEquals(40 * 100, overflow.overflowPixelCount)
		assertEquals(260f, overflow.canvasLeft, 1e-2f)
		assertEquals(300f, overflow.canvasTop, 1e-2f)
		assertEquals(300f, overflow.canvasRight, 1e-2f)
		assertEquals(400f, overflow.canvasBottom, 1e-2f)

		// Also verify SOLID_COLLAPSED with spread UVs + plan (and without placementByLayerId):
		// Mesh covers entire [0..100, 0..100] -> must report ZERO overflow (null)!
		val meshFull = quadMesh("mesh_full", aid, "layer_def", 100f, 100f, ox = 200f, oy = 300f)
		val config = AtlasPackConfig(pageSize = 256, maxPages = 1, safetyMarginPx = 2, compressUniformRegions = true)
		val (solidPlan, _) = AtlasEngine.solve(pool, listOf(meshFull), config, AtlasMode.AUTO)
		val solidPlacement = assertNotNull(solidPlan.placementForMesh("mesh_full"))
		assertEquals(AtlasIslandKind.SOLID_COLLAPSED, solidPlacement.kind)
		val projectedUvs = SceneStateMapper.projectAssetUvsToAtlas(
			assetUvs = meshFull.assetUvs,
			placement = solidPlacement,
			pageWidth = 256,
			pageHeight = 256,
			assetWidth = 100,
			assetHeight = 100,
		)
		val drawableFullCollapsed = Drawable(
			id = DrawableId("mesh_full"),
			name = "FullSolid",
			mesh = DrawableMesh(
				positions = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
				uvs = projectedUvs,
				indices = intArrayOf(0, 1, 2, 0, 2, 3),
			),
			parentDeformerId = warpId,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			geometryGrid = null,
		)
		val rigFull = rig.copy(
			puppet = puppet.copy(drawables = listOf(drawableFullCollapsed)),
			layerIdByDrawableId = mapOf("mesh_full" to "layer_def"),
		)
		val planOnlyAtlas = PackedAtlas(pages = listOf(dummyPage), placementByLayerId = emptyMap(), plan = solidPlan)
		assertNull(
			AssetPaintEngine.detectDrawableOverflow(drawableFullCollapsed, rigFull, source, pool, planOnlyAtlas),
			"Full-coverage SOLID_COLLAPSED drawable via plan must report zero overflow",
		)
	}

	@Test
	fun p2_3b_meshNodeOfAndDetectOverflowAccurateOnSharedAndModifierDrawables() {
		// 1. Shared drawable referencing textureSourceId (no own layerId in rig.layerIdByDrawableId).
		val sharedAid = AssetId("shared_asset")
		val sharedRaster = patternedRaster(80, 80, 13)
		val modAid = AssetId("mod_tile_asset")
		val modRaster = patternedRaster(60, 60, 17)
		val pool = AssetPool(
			assets = listOf(
				ImageAsset(sharedAid, "Shared", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(sharedRaster)),
				ImageAsset(modAid, "ModTile", null, AssetKind.BITMAP, AssetOrigin.MODIFIER_DERIVED, DirectRasterPixelData(modRaster)),
			),
		)
		val sharedRec = SceneLayerRecord(LayerId("layer_base"), sharedAid, "Base", bounds = LayerBounds(20, 40, 80, 80))
		val source = AssetBackedSourceArt(256, 256, pool, listOf(sharedRec))

		val baseMesh = quadMesh("mesh_base", sharedAid, "layer_base", 80f, 80f, ox = 20f, oy = 40f)
		val packConfig = AtlasPackConfig(pageSize = 256, maxPages = 1, safetyMarginPx = 2, rotationMode = AtlasRotationMode.NONE, compressUniformRegions = false)
		val (plan, _) = AtlasEngine.solve(pool, listOf(baseMesh), packConfig, AtlasMode.AUTO)
		val basePlace = assertNotNull(plan.placementForMesh("mesh_base"))

		// Shared drawable covers [0..50, 0..80] of the 80x80 shared asset -> overflow must be [50..80, 0..80].
		val sharedAssetUvs = floatArrayOf(0f, 0f, 50f, 0f, 50f, 80f, 0f, 80f)
		val sharedPageUvs = SceneStateMapper.projectAssetUvsToAtlas(sharedAssetUvs, basePlace, 256, 256)
		val sharedDrawable = Drawable(
			id = DrawableId("mesh_shared_clone"),
			name = "SharedClone",
			mesh = DrawableMesh(
				positions = floatArrayOf(20f, 40f, 70f, 40f, 70f, 120f, 20f, 120f),
				uvs = sharedPageUvs,
				indices = intArrayOf(0, 1, 2, 0, 2, 3),
			),
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			geometryGrid = null,
			textureSourceId = DrawableId("mesh_base"),
		)

		// 2. Modifier drawable whose tile lives ONLY in rig.puppet.atlas (not in PackedAtlas.placementByLayerId or plan).
		// Tile placed at (32, 48) on a 256x256 puppet atlas page with scale 1.0, covering [0..40, 0..60] of 60x60 modRaster!
		val modTileId = AtlasTileId("mod_tile_asset")
		val modTilePlacement = io.github.psd2live.rig.model.AtlasPlacement(
			pageIndex = 0,
			positionX = 32f,
			positionY = 48f,
			scaleX = 1f,
			scaleY = 1f,
			rotationDegrees = 0f,
		)
		val modUvs = floatArrayOf(
			32f / 256f, 48f / 256f,
			(32f + 40f) / 256f, 48f / 256f,
			(32f + 40f) / 256f, (48f + 60f) / 256f,
			32f / 256f, (48f + 60f) / 256f,
		)
		val modDrawable = Drawable(
			id = DrawableId("mesh_mod_lip"),
			name = "ModLip",
			mesh = DrawableMesh(
				positions = floatArrayOf(100f, 100f, 140f, 100f, 140f, 160f, 100f, 160f),
				uvs = modUvs,
				indices = intArrayOf(0, 1, 2, 0, 2, 3),
			),
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			geometryGrid = null,
			atlasTileId = modTileId,
		)
		val puppetAtlas = PuppetAtlas(
			pages = listOf(io.github.psd2live.rig.model.AtlasPage(256, 256)),
			tiles = listOf(AtlasTile(id = modTileId, name = "ModTile", width = 60, height = 60, placement = modTilePlacement)),
		)
		val puppet = PuppetModel(
			parameters = emptyList(),
			parts = emptyList(),
			deformers = emptyList(),
			drawables = listOf(sharedDrawable, modDrawable),
			rootChildren = emptyList(),
			rootPartId = null,
			canvasWidth = 256f,
			canvasHeight = 256f,
			atlas = puppetAtlas,
		)
		val rig = BuiltRig(
			puppet = puppet,
			pageByDrawableId = mapOf("mesh_base" to 0, "mesh_shared_clone" to 0, "mesh_mod_lip" to 0),
			sourceBoundsByDrawableId = emptyMap(),
			layerIdByDrawableId = mapOf("mesh_base" to "layer_base"),
			faceCenterX = 128f,
			faceCenterY = 128f,
			faceRadiusX = 64f,
			faceRadiusY = 64f,
			warnings = emptyList(),
		)
		val dummyPage = AtlasPage(BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB))
		val atlas = PackedAtlas(pages = listOf(dummyPage), placementByLayerId = emptyMap(), plan = plan)

		val sharedOverflow = assertNotNull(
			AssetPaintEngine.detectDrawableOverflow(sharedDrawable, rig, source, pool, atlas),
			"Shared drawable via textureSourceId must resolve asset and detect overflow [50..80, 0..80]",
		)
		assertEquals(50, sharedOverflow.assetMinX)
		assertEquals(80, sharedOverflow.assetMaxX)
		assertEquals(30 * 80, sharedOverflow.overflowPixelCount)
		assertEquals(70f, sharedOverflow.canvasLeft, 1e-2f)
		assertEquals(100f, sharedOverflow.canvasRight, 1e-2f)

		val modOverflow = assertNotNull(
			AssetPaintEngine.detectDrawableOverflow(modDrawable, rig, source, pool, atlas),
			"Modifier drawable via puppet.atlas tile must unproject UVs and detect overflow [40..60, 0..60]",
		)
		assertEquals(40, modOverflow.assetMinX)
		assertEquals(0, modOverflow.assetMinY)
		assertEquals(60, modOverflow.assetMaxX)
		assertEquals(60, modOverflow.assetMaxY)
		assertEquals(20 * 60, modOverflow.overflowPixelCount)
	}

	@Test
	fun p2_4a_applyPropagatesCheckCancelledAcrossAllAtlasEdits() = runBlocking {
		val doc = multiMeshDocument(mode = AtlasMode.AUTO, withPlan = false)
		val model = WorkspacePreviewBuilder().build(doc)

		val edits = listOf(
			WorkspaceTextureEdit.SetPixelDensity(listOf("layer_a"), density = 1.5f, lock = false),
			WorkspaceTextureEdit.SetTile("layer_a", AtlasTilePin(0, 120, 120, 0f)),
			WorkspaceTextureEdit.SetBudget(padding = 4),
			WorkspaceTextureEdit.Pack(byMesh = false, layerIds = listOf("layer_a")),
			WorkspaceTextureEdit.TakeOver(auto = false, byMesh = true),
		)

		for (edit in edits) {
			// Allow the entry checkCancelled() on line 1 of apply() to pass (call #1), then cancel on call #2+ inside the branch!
			val calls = AtomicInteger(0)
			assertFailsWith<CancellationException>("Expected checkCancelled to be honored inside ${edit::class.simpleName}") {
				WorkspaceTextureEdits.apply(doc, model, edit) {
					if (calls.incrementAndGet() >= 2) throw CancellationException("cancelled inside ${edit::class.simpleName}")
				}
			}
		}
	}

	@Test
	fun p2_4b_budgetPreservesCustomCellSizePx() = runBlocking {
		val customConfig = AtlasPackConfig(
			pageSize = 512,
			maxPages = 2,
			safetyMarginPx = 2,
			rotationMode = AtlasRotationMode.NONE,
			compressUniformRegions = false,
			cellSizePx = 8,
		)
		val doc = multiMeshDocument(mode = AtlasMode.AUTO, withPlan = true, config = customConfig)
		val model = WorkspacePreviewBuilder().build(doc)

		val updated = WorkspaceTextureEdits.apply(
			doc,
			model,
			WorkspaceTextureEdit.SetBudget(padding = 4),
		)
		assertEquals(8, updated.atlas.config.cellSizePx, "SetBudget must preserve existing cellSizePx instead of resetting to 4")
		assertEquals(4, updated.atlas.config.safetyMarginPx)
		assertEquals(8, updated.atlas.plan?.config?.cellSizePx)
	}

	@Test
	fun p2_4c_partialPackWhenDocumentPlanIsNullMaterializesBaselineAndOnlyRepacksRequestedLayers() = runBlocking {
		val builder = WorkspacePreviewBuilder()
		val docNoPlan = multiMeshDocument(mode = AtlasMode.AUTO, withPlan = false)
		assertNull(docNoPlan.atlas.plan)
		val model0 = builder.build(docNoPlan)
		val baselineFromModel = assertNotNull(model0.atlas.plan)

		// Move layer_b & layer_c to distinct custom positions in a model plan to prove partial pack keeps baseline placements verbatim!
		val pA0 = assertNotNull(baselineFromModel.placementForMesh("mesh_a"))
		val pB0 = assertNotNull(baselineFromModel.placementForMesh("mesh_b")).copy(x = 200, y = 100)
		val pC0 = assertNotNull(baselineFromModel.placementForMesh("mesh_c")).copy(x = 320, y = 220)
		val customModelPlan = baselineFromModel.copy(
			placements = mapOf(pA0.islandId to pA0, pB0.islandId to pB0, pC0.islandId to pC0),
		)
		val modelWithBaseline = model0.copy(atlas = model0.atlas.copy(plan = customModelPlan))

		val packed1 = WorkspaceTextureEdits.apply(
			docNoPlan,
			modelWithBaseline,
			WorkspaceTextureEdit.Pack(byMesh = false, layerIds = listOf("layer_a")),
		)
		assertEquals(AtlasMode.MANUAL, packed1.atlas.mode)
		val plan1 = assertNotNull(packed1.atlas.plan)
		assertEquals(200, plan1.placementForMesh("mesh_b")!!.x, "Unrequested layer_b must stay at baseline X")
		assertEquals(100, plan1.placementForMesh("mesh_b")!!.y, "Unrequested layer_b must stay at baseline Y")
		assertTrue(plan1.placementForMesh("mesh_b")!!.shaped, "Unrequested layer_b must keep shaped=true")
		assertEquals(320, plan1.placementForMesh("mesh_c")!!.x, "Unrequested layer_c must stay at baseline X")
		assertEquals(220, plan1.placementForMesh("mesh_c")!!.y, "Unrequested layer_c must stay at baseline Y")
		assertTrue(plan1.placementForMesh("mesh_c")!!.shaped, "Unrequested layer_c must keep shaped=true")
		assertTrue(!plan1.placementForMesh("mesh_a")!!.shaped, "Requested layer_a must be repacked with shaped=false")

		// Also verify when BOTH document.atlas.plan == null AND model.atlas.plan == null (materializes baseline via AtlasEngine.solve):
		val modelWithoutPlan = model0.copy(atlas = model0.atlas.copy(plan = null))
		val expectedBaseline = AtlasEngine.solve(docNoPlan.assets, docNoPlan.scene.meshes, docNoPlan.atlas.config, docNoPlan.atlas.mode).first
		val packed2 = WorkspaceTextureEdits.apply(
			docNoPlan,
			modelWithoutPlan,
			WorkspaceTextureEdit.Pack(byMesh = false, layerIds = listOf("layer_a")),
		)
		val plan2 = assertNotNull(packed2.atlas.plan)
		assertEquals(expectedBaseline.placementForMesh("mesh_b")!!.x, plan2.placementForMesh("mesh_b")!!.x)
		assertEquals(expectedBaseline.placementForMesh("mesh_b")!!.y, plan2.placementForMesh("mesh_b")!!.y)
		assertEquals(expectedBaseline.placementForMesh("mesh_c")!!.x, plan2.placementForMesh("mesh_c")!!.x)
		assertEquals(expectedBaseline.placementForMesh("mesh_c")!!.y, plan2.placementForMesh("mesh_c")!!.y)
		assertTrue(!plan2.placementForMesh("mesh_a")!!.shaped)
		assertTrue(plan2.placementForMesh("mesh_b")!!.shaped)
		assertTrue(plan2.placementForMesh("mesh_c")!!.shaped)
	}

	@Test
	fun p2_5_documentEditsSettingsSyncsAtlasConfig() = runBlocking {
		val customConfig = AtlasPackConfig(pageSize = 512, maxPages = 2, safetyMarginPx = 2, cellSizePx = 8)
		val doc = multiMeshDocument(mode = AtlasMode.AUTO, withPlan = false, config = customConfig)
		val model = WorkspacePreviewBuilder().build(doc)

		// 1. Direct WorkspaceDocumentEdits.settings() with nested `atlas` patch:
		val atlasChanges = buildJsonObject {
			putJsonObject(WorkspaceSettingsCodec.ATLAS) {
				put("pageSize", 2048)
				put("maxPages", 4)
				put("safetyMarginPx", 6)
				put("rotationMode", "FREE_ANGLE")
				put("allowHollowNesting", false)
			}
		}
		val afterDirect = WorkspaceDocumentEdits.settings(doc, model, atlasChanges)
		assertEquals(2048, afterDirect.atlas.config.pageSize)
		assertEquals(4, afterDirect.atlas.config.maxPages)
		assertEquals(6, afterDirect.atlas.config.safetyMarginPx)
		assertEquals(AtlasRotationMode.FREE_ANGLE, afterDirect.atlas.config.rotationMode)
		assertTrue(!afterDirect.atlas.config.allowHollowNesting)
		assertEquals(8, afterDirect.atlas.config.cellSizePx, "settings() should preserve existing cellSizePx")

		// 2. Via WorkspaceDocumentEdits.apply("settings_update", ...) with legacy scalar changes:
		val scalarChanges = buildJsonObject {
			put("atlasSize", 1024)
			put("texturePadding", 5)
		}
		val afterApply = WorkspaceDocumentEdits.apply(
			WorkspaceDocumentOperation("settings_update", buildJsonObject { put("changes", scalarChanges) }),
			doc,
			model,
		)
		assertEquals(1024, afterApply.atlas.config.pageSize)
		assertEquals(5, afterApply.atlas.config.safetyMarginPx)
		assertEquals(8, afterApply.atlas.config.cellSizePx)

		// 3. Via WorkspaceGenerationCommands.prepareDraft (which delegates to WorkspaceDocumentEdits.apply("settings_update")):
		val runtime = WorkspaceRuntime(
			rebuild = { d -> WorkspacePreviewBuilder().build(d) },
			rebuildFrom = { d, prev -> WorkspacePreviewBuilder().build(d, prev) },
		)
		val genCommands = WorkspaceGenerationCommands(runtime)
		val draftWithSettings = doc.copy(
			settings = JsonObject(
				doc.settings + (WorkspaceSettingsCodec.ATLAS to WorkspaceSettingsCodec.encodeAtlasConfig(
					AtlasPackConfig(pageSize = 2048, maxPages = 3, safetyMarginPx = 4, rotationMode = AtlasRotationMode.NONE),
				)),
			),
		)
		val prepared = genCommands.prepareDraft(doc, model, draftWithSettings)
		assertEquals(2048, prepared.atlas.config.pageSize)
		assertEquals(3, prepared.atlas.config.maxPages)
		assertEquals(4, prepared.atlas.config.safetyMarginPx)
		assertEquals(AtlasRotationMode.NONE, prepared.atlas.config.rotationMode)
	}
}
