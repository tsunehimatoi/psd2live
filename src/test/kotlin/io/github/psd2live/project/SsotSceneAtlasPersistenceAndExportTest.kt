package io.github.psd2live.project

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.IrFrameRenderer
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigHitArea
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetFolder
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.EncodedPngPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.asset.SceneLayerRecord
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandOverride
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasPageSpec
import io.github.psd2live.document.atlas.AtlasRotationMode
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.PartNode
import io.github.psd2live.document.scene.RotationDeformerNode
import io.github.psd2live.document.scene.SceneChildRef
import io.github.psd2live.document.scene.SceneKeyformEntry
import io.github.psd2live.document.scene.SceneKeyformTargetKind
import io.github.psd2live.document.scene.SceneParameterNode
import io.github.psd2live.document.scene.SceneReferenceNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.WarpDeformerNode
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.compile.FrameSpec
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.scenario.Characters
import io.github.psd2live.targets.cubism.Cmo3Target
import io.github.psd2live.targets.cubism.Moc3Target
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.import.Moc3Import
import io.github.psd2live.targets.runtime.P2lrt
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies SSOT persistence (`assets` + `scene` + `atlas`), zero-decode canonical SHA-256 PNG
 * deduplication, lazy CMO3 0-page-decode import + preview, direct `SceneState -> RigIrCompiler.compileScene ->
 * moc3/p2lrt/cmo3` export roundtrips, and zero border-alpha fade on collapsed uniform solid-color meshes.
 */
class SsotSceneAtlasPersistenceAndExportTest {
	@TempDir
	lateinit var temp: Path

	@Test
	fun v3ArchiveRoundtripsSceneAtlasAndLazyCanonicalSha256WithZeroDecodeDedup() = runBlocking<Unit> {
		val raster = solidRaster(16, 16, 60, 140, 220, 255)
		val pngBytes = PngCodec.write(RasterImage(16, 16, raster.rgba))
		val lazyPixelData = EncodedPngPixelData(pngBytes, { bytes ->
			val img = PngCodec.read(bytes)
			LayerRaster(img.width, img.height, img.rgba)
		})
		assertFalse(lazyPixelData.hasDecodedRaster, "Fresh EncodedPngPixelData must not decode eagerly")

		val assetId = AssetId("asset_lazy_png")
		val asset = ImageAsset(
			id = assetId,
			name = "LazyPng",
			folderId = "folder_main",
			kind = AssetKind.BITMAP,
			origin = AssetOrigin.CMO3_LAYER,
			pixels = lazyPixelData,
		)
		val pool = AssetPool(
			folders = listOf(AssetFolder("folder_main", "Main", parentId = null)),
			assets = listOf(asset),
		)
		val record = SceneLayerRecord(
			id = LayerId("layer_1"),
			assetId = assetId,
			name = "Layer 1",
			groupPath = "",
			kind = SourceLayerKind.Raster,
			visible = true,
			order = 0,
			bounds = LayerBounds(0, 0, 16, 16),
			opacity = 1f,
			clipped = false,
			blend = LayerBlend.Normal,
			channelMask = ChannelMask.ALL,
		)
		val source = AssetBackedSourceArt(64, 64, pool, listOf(record))
		val scene = SceneState(
			canvasWidth = 64,
			canvasHeight = 64,
			parts = listOf(PartNode("PartRoot", "Root", null, listOf(SceneChildRef.MeshRef("Mesh1")))),
			deformers = listOf(
				WarpDeformerNode("Warp1", "Warp", null, "PartRoot", 1, 1, floatArrayOf(0f, 0f, 64f, 0f, 0f, 64f, 64f, 64f)),
				RotationDeformerNode("Rot1", "Rot", "Warp1", "PartRoot", 32f, 32f, 0f, 1f, baseAngle = 5f, flipX = true),
			),
			meshes = listOf(
				ArtMeshNode(
					id = "Mesh1",
					name = "Quad",
					assetId = assetId,
					layerId = "layer_1",
					restPositions = floatArrayOf(0f, 0f, 16f, 0f, 16f, 16f, 0f, 16f),
					assetUvs = floatArrayOf(0f, 0f, 16f, 0f, 16f, 16f, 0f, 16f),
					indices = intArrayOf(0, 1, 2, 0, 2, 3),
					parentDeformerId = "Rot1",
					partId = "PartRoot",
				),
			),
			rootChildren = listOf(SceneChildRef.PartRef("PartRoot")),
			parameters = listOf(SceneParameterNode("ParamAngleX", "Angle X", -30f, 30f, 0f)),
			keyforms = listOf(
				SceneKeyformEntry(
					targetKind = SceneKeyformTargetKind.ROTATION,
					targetId = "Rot1",
					coordinate = mapOf("ParamAngleX" to 30f),
					originX = 32f,
					originY = 32f,
					angle = 12f,
					scale = 1f,
				),
			),
			layers = listOf(record),
			references = listOf(SceneReferenceNode("ref_1", assetId, LayerCanvasRect(4f, 4f, 16f, 16f), rotation = 15f)),
			hitAreas = listOf(RigHitArea("HitHead", "Head", listOf("Mesh1"))),
		)
		val plan = AtlasLayoutPlan(
			mode = AtlasMode.MANUAL,
			config = AtlasPackConfig(pageSize = 512, maxPages = 2, safetyMarginPx = 4, rotationMode = AtlasRotationMode.FREE_ANGLE),
			fit = 1f,
			pages = listOf(AtlasPageSpec(0, 512, 512)),
			placements = mapOf(
				"Mesh1" to AtlasIslandPlacement(
					islandId = "Mesh1",
					assetId = assetId,
					meshIds = listOf("Mesh1"),
					page = 0,
					x = 12,
					y = 18,
					width = 24,
					height = 20,
					sourceX = 0,
					sourceY = 0,
					sourceWidth = 16,
					sourceHeight = 16,
					scaleX = 1f,
					scaleY = 1f,
					rotationDeg = 37.5f,
					kind = AtlasIslandKind.NORMAL,
					safetyMarginPx = 4,
					rotatedOffsetX = 1.75f,
					rotatedOffsetY = -2.25f,
				),
			),
		)
		val atlas = AtlasState(
			mode = AtlasMode.MANUAL,
			config = plan.config,
			overrides = mapOf("Mesh1" to AtlasIslandOverride(density = 1.5f, locked = true)),
			plan = plan,
		)
		val doc = WorkspaceDocument(
			source = source,
			layerVisibility = emptyMap(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty,
			assets = pool,
			scene = scene,
			atlas = atlas,
		)

		// Revision hashing must stay invariant and MUST NOT eagerly decode EncodedPngPixelData.
		val revBefore = WorkspaceRevisions.of(doc)
		assertEquals(revBefore, WorkspaceRevisions.reference(doc))
		assertFalse(lazyPixelData.hasDecodedRaster, "WorkspaceRevisions must never eagerly decode lazy PNG assets")

		val store = WorkspaceStore(temp.resolve("ssot-store"))
		val tree = WorkspaceHistoryTree(doc, revBefore, revBefore)
		val archive = temp.resolve("ssot-roundtrip.psd2live")
		val repo = ProjectRepository(writeHeadCache = false)
		repo.save(
			ProjectSaveCapture("ssot-proj", tree.state(), JsonObject(emptyMap()), null, store, persistFullHistory = true),
			archive,
		)

		// Reopen strictly under REQUIRE_EXPLICIT_CONVERSION (clean v3 must pass!).
		repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val loaded = opened.history.head().snapshot
			assertEquals(scene.canvasWidth, loaded.scene.canvasWidth)
			assertEquals(scene.meshes.size, loaded.scene.meshes.size)
			assertEquals(scene.deformers.size, loaded.scene.deformers.size)
			assertEquals(scene.keyforms.size, loaded.scene.keyforms.size)
			assertEquals(scene.references.size, loaded.scene.references.size)
			assertEquals(scene.hitAreas, loaded.scene.hitAreas)
			assertContentEquals(scene.meshes.single().assetUvs, loaded.scene.meshes.single().assetUvs)

			assertEquals(atlas.mode, loaded.atlas.mode)
			assertEquals(atlas.config, loaded.atlas.config)
			assertEquals(atlas.overrides, loaded.atlas.overrides)
			val loadedPlacement = assertNotNull(loaded.atlas.plan?.placementForMesh("Mesh1"))
			assertEquals(37.5f, loadedPlacement.rotationDeg)
			assertEquals(1.75f, loadedPlacement.rotatedOffsetX)
			assertEquals(-2.25f, loadedPlacement.rotatedOffsetY)

			// Reopened lazy PNG asset must deduplicate against DirectRasterPixelData with 0 eager PNG decode!
			val loadedAsset = assertNotNull(loaded.assets.asset(assetId))
			val loadedPng = assertNotNull(loadedAsset.pixels as? EncodedPngPixelData)
			assertFalse(loadedPng.hasDecodedRaster, "Reopened PNG asset must not be decoded")
			assertTrue(loadedPng.hasCanonicalSha256, "Persisted canonicalSha256 must be restored on reopen")

			val directHash = DirectRasterPixelData(raster).sha256
			val matched = loaded.assets.findByContentHash(directHash, width = 16, height = 16)
			assertEquals(assetId, matched?.id, "Lazy PNG asset must deduplicate by canonicalSha256")
			assertFalse(loadedPng.hasDecodedRaster, "Canonical SHA-256 deduplication must perform 0 PNG decodes")

			// Revision stays identical even after lazily decoding later.
			val revLoadedBeforeDecode = WorkspaceRevisions.of(loaded)
			loadedPng.decodeRaster()
			assertTrue(loadedPng.hasDecodedRaster)
			assertEquals(revLoadedBeforeDecode, WorkspaceRevisions.of(loaded))
		}
	}

	@Test
	fun lazyCmo3ImportAndDirectScenePreviewBuildPerformZeroPageDecodes() {
		val base = Characters.head(physics = false)
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = false }
		val basePreview = pipeline.buildPreview(base.source, base.config())
		val ir = RigIrCompiler.compile(basePreview, tileArt = true)
		val cmo3Bytes = Cmo3.write(Cmo3Target().convert(ir, ExportOptions("lazy-cmo3")).model)

		val imported = Cmo3ModelImport.prepareLazyScene(cmo3Bytes, folderName = "HeroCmo3", sourceUri = "hero.cmo3")
		assertEquals(AtlasMode.EXTERNAL, imported.atlas.mode)
		assertNotNull(imported.atlas.plan)
		assertTrue(imported.scene.meshes.isNotEmpty())
		val cmo3Assets = imported.assets.cmo3Assets()
		assertTrue(cmo3Assets.isNotEmpty())
		for (asset in cmo3Assets) {
			val png = assertNotNull(asset.pixels as? EncodedPngPixelData)
			assertFalse(png.hasDecodedRaster, "Cmo3ModelImport.prepareLazyScene must perform 0 eager PNG decodes")
		}

		val (preview, atlasOutput) = pipeline.buildPreviewFromScene(
			assets = imported.assets,
			scene = imported.scene,
			atlas = imported.atlas,
			rigEdits = imported.config.rigEdits,
			config = imported.config,
		)
		assertEquals(imported.scene.meshes.size, preview.rig.puppet.drawables.size)
		for (asset in cmo3Assets) {
			val png = asset.pixels as EncodedPngPixelData
			assertFalse(png.hasDecodedRaster, "buildPreviewFromScene(EXTERNAL) must perform 0 eager PNG decodes")
		}

		val compiledIr = RigIrCompiler.compileScene(
			assets = imported.assets,
			scene = imported.scene,
			atlasOutput = atlasOutput,
			rigEdits = imported.config.rigEdits,
			config = imported.config,
		)
		assertEquals(imported.scene.meshes.size, compiledIr.meshes.size)
		for (asset in cmo3Assets) {
			val png = asset.pixels as EncodedPngPixelData
			assertFalse(png.hasDecodedRaster, "RigIrCompiler.compileScene(EXTERNAL) must perform 0 eager PNG decodes")
		}
	}

	@Test
	fun sceneStateCompileSceneExportsMoc3P2lrtCmo3AndZeroSolidBorderFade() {
		// 1. Scene with BOTH a gradient textured mesh and a 512x512 uniform solid-color mesh (SOLID_COLLAPSED).
		val solidAssetId = AssetId("asset_solid_512")
		val texturedAssetId = AssetId("asset_grad_64")
		val solidRgba = solidRaster(512, 512, 40, 180, 90, 255)
		val gradRgba = gradientRaster(64, 64)
		val pool = AssetPool(
			assets = listOf(
				ImageAsset(solidAssetId, "SolidBg", null, AssetKind.BITMAP, AssetOrigin.USER_IMPORT, DirectRasterPixelData(solidRgba)),
				ImageAsset(texturedAssetId, "GradFg", null, AssetKind.BITMAP, AssetOrigin.USER_IMPORT, DirectRasterPixelData(gradRgba)),
			),
		)
		val layers = listOf(
			SceneLayerRecord(LayerId("l_solid"), solidAssetId, "SolidBg", "", SourceLayerKind.Raster, true, 0, LayerBounds(0, 0, 512, 512), 1f, false, LayerBlend.Normal, ChannelMask.ALL),
			SceneLayerRecord(LayerId("l_grad"), texturedAssetId, "GradFg", "", SourceLayerKind.Raster, true, 1, LayerBounds(200, 200, 64, 64), 1f, false, LayerBlend.Normal, ChannelMask.ALL),
		)
		val scene = SceneState(
			canvasWidth = 512,
			canvasHeight = 512,
			parts = listOf(PartNode("PartMain", "Main", null, listOf(SceneChildRef.MeshRef("MeshSolid"), SceneChildRef.MeshRef("MeshGrad")))),
			deformers = listOf(
				RotationDeformerNode("RotRoot", "Root", null, "PartMain", 256f, 256f),
			),
			meshes = listOf(
				ArtMeshNode(
					id = "MeshSolid",
					name = "SolidBg",
					assetId = solidAssetId,
					layerId = "l_solid",
					restPositions = floatArrayOf(-256f, -256f, 256f, -256f, 256f, 256f, -256f, 256f),
					assetUvs = floatArrayOf(0f, 0f, 512f, 0f, 512f, 512f, 0f, 512f),
					indices = intArrayOf(0, 1, 2, 0, 2, 3),
					parentDeformerId = "RotRoot",
					partId = "PartMain",
					drawOrder = 400f,
				),
				ArtMeshNode(
					id = "MeshGrad",
					name = "GradFg",
					assetId = texturedAssetId,
					layerId = "l_grad",
					restPositions = floatArrayOf(-32f, -32f, 32f, -32f, 32f, 32f, -32f, 32f),
					assetUvs = floatArrayOf(0f, 0f, 64f, 0f, 64f, 64f, 0f, 64f),
					indices = intArrayOf(0, 1, 2, 0, 2, 3),
					parentDeformerId = "RotRoot",
					partId = "PartMain",
					drawOrder = 600f,
				),
			),
			rootChildren = listOf(SceneChildRef.PartRef("PartMain")),
			parameters = listOf(SceneParameterNode("ParamAngleZ", "Angle Z", -30f, 30f, 0f)),
			layers = layers,
		)
		val atlasConfig = AtlasPackConfig(pageSize = 512, maxPages = 2, safetyMarginPx = 2, compressUniformRegions = true)
		val atlasOutput = AtlasEngine.solveAndBake(pool, scene, atlasConfig, AtlasMode.AUTO)
		val solidPlacement = assertNotNull(atlasOutput.plan.placementForMesh("MeshSolid"))
		assertEquals(AtlasIslandKind.SOLID_COLLAPSED, solidPlacement.kind, "512x512 solid mesh must collapse to SOLID_COLLAPSED")

		// Compile RigIR directly from SceneState with tileArt = true for all 3 targets.
		val ir = RigIrCompiler.compileScene(pool, scene, atlasOutput, tileArt = true)
		assertEquals(2, ir.meshes.size)
		assertTrue(ir.textures.tileArt.isNotEmpty(), "tileArt must be populated for Cmo3Target")
		assertTrue(ir.authoring.sources.isNotEmpty(), "authoring.sources must be populated for Cmo3Target")

		// Target 1: MOC3 export + readback
		val mocBundle = Moc3Target.bundle(ir, ExportOptions("scene-roundtrip"))
		val mocBytes = mocBundle.files.first { it.name.endsWith(".moc3") }.bytes
		val reimportedMoc = Moc3Import.fromMocDocument(Moc3.read(mocBytes), null)
		assertEquals(setOf("MeshSolid", "MeshGrad"), reimportedMoc.meshes.map { it.id }.toSet())
		assertEquals(setOf("ParamAngleZ"), reimportedMoc.parameters.map { it.id }.toSet())

		// Target 2: P2LRT deterministic export
		val p2lrtA = P2lrt.write(ir)
		val p2lrtB = P2lrt.write(ir)
		assertTrue(p2lrtA.size > 32)
		assertContentEquals(p2lrtA, p2lrtB, "P2LRT export from SceneState must be byte-for-byte deterministic")

		// Target 3: CMO3 export + readback
		val cmo3Converted = Cmo3Target().convert(ir, ExportOptions("scene-roundtrip"))
		val cmo3Bytes = Cmo3.write(cmo3Converted.model)
		val cmo3Root = Cmo3.read(cmo3Bytes).root as? CModelSource
		assertNotNull(cmo3Root)
		val reimportedCmo3 = Cmo3Import.fromModelSource(cmo3Root)
		assertEquals(setOf("MeshSolid", "MeshGrad"), reimportedCmo3.meshes.map { it.id }.toSet())

		// Render SOLID_COLLAPSED mesh via IrFrameRenderer -> verify 0 border-alpha fade near edges!
		val rendered = IrFrameRenderer.open(ir, false).use { renderer ->
			renderer.render(emptyMap(), 0f, FrameSpec(0f, 0f, 512f, 512f, 512, 512)).argb
		}
		for ((px, py) in listOf(4 to 4, 256 to 4, 507 to 4, 4 to 256, 507 to 256, 4 to 507, 507 to 507)) {
			val argb = rendered[py * 512 + px]
			val alpha = (argb ushr 24) and 0xFF
			assertEquals(255, alpha, "SOLID_COLLAPSED edge pixel ($px, $py) must have full alpha 255 (zero border fade)")
		}

		// 2. Also verify live AtlasLayout uniform solid-color collapse has 0 border-alpha fade (P0 fix).
		val solidOnlyLayer = WorkspaceSourceLayer(
			id = LayerId("solid_layer"),
			name = "SolidLayer",
			groupPath = "",
			kind = SourceLayerKind.Raster,
			visible = true,
			order = 0,
			bounds = LayerBounds(0, 0, 512, 512),
			opacity = 1f,
			clipped = false,
			blend = LayerBlend.Normal,
			channelMask = ChannelMask.ALL,
			raster = solidRgba,
			sourceAssetId = null,
			sourceSpatialReferenceId = null,
			derived = false,
		)
		val legacySolidSource = WorkspaceSourceArt(512, 512, listOf(solidOnlyLayer), emptyList())
		val legacyConfig = PipelineConfig(
			meshOnly = true,
			generateDeformers = false,
			atlas = AtlasState(
				config = AtlasPackConfig(pageSize = 512, maxPages = 1, safetyMarginPx = 2, compressUniformRegions = true),
			),
		)
		val legacyPreview = PSD2LivePipeline().apply { deferRuntimeBundles = true }.buildPreview(legacySolidSource, legacyConfig)
		assertTrue("solid_layer" in legacyPreview.atlas.collapsedLayerIds, "Live AtlasLayout must collapse uniform 512x512 layer")
		val legacyRendered = IrFrameRenderer.open(RigIrCompiler.compile(legacyPreview), false).use { renderer ->
			renderer.render(emptyMap(), 0f, FrameSpec(0f, 0f, 512f, 512f, 512, 512)).argb
		}
		for ((px, py) in listOf(8 to 8, 256 to 8, 503 to 8, 8 to 256, 503 to 256, 8 to 503, 503 to 503)) {
			val argb = legacyRendered[py * 512 + px]
			val alpha = (argb ushr 24) and 0xFF
			assertEquals(255, alpha, "Live AtlasLayout collapsed solid pixel ($px, $py) must have alpha 255 (no border fade)")
		}
	}

	private fun solidRaster(width: Int, height: Int, r: Int, g: Int, b: Int, a: Int): LayerRaster {
		val rgba = ByteArray(width * height * 4)
		var i = 0
		while (i < rgba.size) {
			rgba[i] = r.toByte()
			rgba[i + 1] = g.toByte()
			rgba[i + 2] = b.toByte()
			rgba[i + 3] = a.toByte()
			i += 4
		}
		return LayerRaster(width, height, rgba)
	}

	private fun gradientRaster(width: Int, height: Int): LayerRaster {
		val rgba = ByteArray(width * height * 4)
		for (y in 0 until height) {
			for (x in 0 until width) {
				val idx = (y * width + x) * 4
				rgba[idx] = ((x * 255) / maxOf(1, width - 1)).toByte()
				rgba[idx + 1] = ((y * 255) / maxOf(1, height - 1)).toByte()
				rgba[idx + 2] = 180.toByte()
				rgba[idx + 3] = 255.toByte()
			}
		}
		return LayerRaster(width, height, rgba)
	}
}
