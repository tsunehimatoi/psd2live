/**
 * Verifies immediate-mode residency, identity reuse, lazy PNG decoding, modifier asset packing,
 * and array-based fast paths for motion, physics, and live pose evaluation.
 */
package io.github.psd2live.core

import androidx.compose.ui.graphics.asSkiaBitmap
import io.github.psd2live.application.WorkspaceInitialModifiers
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceRuntime
import io.github.psd2live.application.WorkspaceSourceImporter
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.core.scene.SceneMutations
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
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
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasPageSpec
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.SceneKeyformEntry
import io.github.psd2live.document.scene.SceneKeyformTargetKind
import io.github.psd2live.document.scene.SceneParameterNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.WarpDeformerNode
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.migration.ProjectMigrationGateway
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.project.config
import io.github.psd2live.scenario.Characters
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.WorkspaceStateCodec
import io.github.psd2live.ui.toDirectSourceRenderBinding
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ImmediateModeResidencyAndPerfTest {
	@TempDir
	lateinit var temp: Path

	private fun solidRgba(w: Int, h: Int, r: Int, g: Int, b: Int, a: Int = 255): LayerRaster {
		val data = ByteArray(w * h * 4)
		var i = 0
		for (y in 0 until h) {
			for (x in 0 until w) {
				// Slight gradient so islands are NORMAL (not solid-collapsed).
				data[i++] = ((r + x) and 0xFF).toByte()
				data[i++] = ((g + y) and 0xFF).toByte()
				data[i++] = (b and 0xFF).toByte()
				data[i++] = a.toByte()
			}
		}
		return LayerRaster(w, h, data)
	}

	private fun twoMeshSceneDoc(): WorkspaceDocument {
		val r1 = solidRgba(32, 32, 100, 40, 20)
		val r2 = solidRgba(32, 32, 20, 90, 180)
		val a1 = ImageAsset(AssetId("a1"), "A1", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(r1))
		val a2 = ImageAsset(AssetId("a2"), "A2", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(r2))
		val pool = AssetPool(assets = listOf(a1, a2))
		val m1 = ArtMeshNode(
			id = "m1",
			name = "M1",
			assetId = a1.id,
			restPositions = floatArrayOf(0f, 0f, 32f, 0f, 32f, 32f, 0f, 32f),
			assetUvs = floatArrayOf(0f, 0f, 32f, 0f, 32f, 32f, 0f, 32f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
			parentDeformerId = "w1",
		)
		val m2 = ArtMeshNode(
			id = "m2",
			name = "M2",
			assetId = a2.id,
			restPositions = floatArrayOf(40f, 0f, 72f, 0f, 72f, 32f, 40f, 32f),
			assetUvs = floatArrayOf(0f, 0f, 32f, 0f, 32f, 32f, 0f, 32f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val warp = WarpDeformerNode(
			id = "w1",
			name = "Warp1",
			rows = 1,
			columns = 1,
			controlPoints = floatArrayOf(0f, 0f, 32f, 0f, 0f, 32f, 32f, 32f),
		)
		val param = SceneParameterNode("p1", "P1", -1f, 1f, 0f)
		val scene = SceneState(
			canvasWidth = 128,
			canvasHeight = 128,
			deformers = listOf(warp),
			meshes = listOf(m1, m2),
			parameters = listOf(param),
		)
		return WorkspaceDocument(
			source = AssetBackedSourceArt(128, 128, pool, emptyList()),
			layerVisibility = emptyMap(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty,
			assets = pool,
			scene = scene,
			atlas = AtlasState(mode = AtlasMode.AUTO, config = AtlasPackConfig(pageSize = 256)),
		)
	}

	@Test
	fun nonAtlasEditsPreserveExactAtlasPageAndUntouchedMeshArrayIdentity() = runBlocking {
		val builder = WorkspacePreviewBuilder()
		val doc1 = twoMeshSceneDoc()
		val p1 = builder.build(doc1)
		assertTrue(p1.atlas.pages.isNotEmpty())
		val page0 = p1.atlas.pages[0]
		assertEquals(BufferedImage.TYPE_INT_ARGB, page0.image.type)
		assertFalse(p1.runtimeBundle.isMaterialized, "Interactive preview must defer .moc3 runtimeBundle compilation")
		val d2Before = p1.rig.puppet.drawables.single { it.id.raw == "m2" }

		// 1. Rest vertex edit on m1.
		val movedVerts = doc1.scene.requireMesh("m1").restPositions.copyOf().also { it[0] += 3f }
		val doc2 = doc1.withScene(SceneMutations.editMeshVertices(doc1.scene, "m1", movedVerts))
		val p2 = builder.build(doc2, p1)
		assertSame(page0, p2.atlas.pages[0], "Vertex edit must reuse identical AtlasPage instance")
		assertSame(page0.image, p2.atlas.pages[0].image, "Vertex edit must reuse identical BufferedImage instance")
		val d2AfterVertex = p2.rig.puppet.drawables.single { it.id.raw == "m2" }
		val d2MeshBefore = requireNotNull(d2Before.mesh)
		val d2MeshAfter = requireNotNull(d2AfterVertex.mesh)
		assertSame(d2MeshBefore.uvs, d2MeshAfter.uvs, "Untouched mesh must preserve UV FloatArray identity")
		assertSame(d2MeshBefore.indices, d2MeshAfter.indices, "Untouched mesh must preserve index IntArray identity")

		// 2. Warp deformer edit.
		val warpPts = floatArrayOf(-2f, -2f, 34f, 0f, 0f, 32f, 32f, 32f)
		val doc3 = doc2.withScene(SceneMutations.editWarpControlPoints(doc2.scene, "w1", warpPts))
		val p3 = builder.build(doc3, p2)
		assertSame(page0, p3.atlas.pages[0], "Warp edit must reuse identical AtlasPage instance")
		assertSame(page0.image, p3.atlas.pages[0].image, "Warp edit must reuse identical BufferedImage instance")

		// 3. Keyform edit.
		val kf = SceneKeyformEntry(
			targetKind = SceneKeyformTargetKind.MESH,
			targetId = "m1",
			coordinate = mapOf("p1" to 1f),
			vertexDeltas = FloatArray(8) { if (it == 0) 2f else 0f },
		)
		val doc4 = doc3.withScene(doc3.scene.copy(keyforms = listOf(kf)))
		val p4 = builder.build(doc4, p3)
		assertSame(page0, p4.atlas.pages[0], "Keyform edit must reuse identical AtlasPage instance")

		// 4. Draw order edit.
		val doc5 = doc4.withScene(doc4.scene.updateMesh("m1") { it.copy(drawOrder = 700f) })
		val p5 = builder.build(doc5, p4)
		assertSame(page0, p5.atlas.pages[0], "Draw order edit must reuse identical AtlasPage instance")
	}

	@Test
	fun externalLazyPngPageNeverDecodesBeforeRenderAndReusesSameInstanceAcrossEdits() {
		val r = solidRgba(64, 64, 50, 120, 200)
		val pngBytes = PngCodec.write(RasterImage(r.width, r.height, r.rgba))
		val px = EncodedPngPixelData(pngBytes, { bytes ->
			val img = PngCodec.read(bytes)
			LayerRaster(img.width, img.height, img.rgba)
		})
		val asset = ImageAsset(AssetId("ext_p0"), "Page0", null, AssetKind.BITMAP, AssetOrigin.CMO3_LAYER, px)
		val pool = AssetPool(assets = listOf(asset))
		val mesh = ArtMeshNode(
			id = "ext_m1",
			name = "ExtMesh",
			assetId = asset.id,
			restPositions = floatArrayOf(0f, 0f, 64f, 0f, 64f, 64f, 0f, 64f),
			assetUvs = floatArrayOf(0f, 0f, 64f, 0f, 64f, 64f, 0f, 64f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val plan = AtlasLayoutPlan(
			mode = AtlasMode.EXTERNAL,
			config = AtlasPackConfig(pageSize = 256),
			fit = 1f,
			pages = listOf(AtlasPageSpec(0, 64, 64)),
			placements = mapOf(
				"ext_0" to AtlasIslandPlacement(
					islandId = "ext_0",
					assetId = asset.id,
					meshIds = listOf("ext_m1"),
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
			source = AssetBackedSourceArt(64, 64, pool, emptyList()),
			layerVisibility = emptyMap(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty,
			assets = pool,
			scene = SceneState(64, 64, meshes = listOf(mesh)),
			atlas = AtlasState(mode = AtlasMode.EXTERNAL, config = AtlasPackConfig(pageSize = 256), plan = plan),
		)

		// Hashing and building preview must NOT decode lazy PNG pixels.
		val rev = WorkspaceRevisions.of(doc)
		assertEquals(WorkspaceRevisions.reference(doc), rev)
		assertEquals(doc.hashCode(), doc.hashCode())
		assertFalse(px.hasDecodedRaster, "hashCode() and WorkspaceRevisions.of() must not decode lazy PNG bytes")

		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
		val p1 = pipeline.buildPreviewFromScene(doc.assets, doc.scene, doc.atlas, doc.rigEdits, doc.config()).first
		assertFalse(px.hasDecodedRaster, "buildPreviewFromScene must not decode lazy EXTERNAL PNG bytes")
		assertFalse(p1.atlas.pages[0].hasDecodedImage, "EXTERNAL AtlasPage must stay lazy until first GPU render")

		// Trigger first image decode once, then edit a vertex: must reuse exact same AtlasPage and BufferedImage.
		val img1 = p1.atlas.pages[0].image
		val doc2 = doc.withScene(doc.scene.updateMesh("ext_m1") { it.copy(drawOrder = 600f) })
		val p2 = pipeline.buildPreviewFromScene(doc2.assets, doc2.scene, doc2.atlas, doc2.rigEdits, doc2.config()).first
		assertSame(p1.atlas.pages[0], p2.atlas.pages[0])
		assertSame(img1, p2.atlas.pages[0].image)
	}

	@Test
	fun modifierDerivedDurableAssetsSurviveWorkspaceStateCodecDocument() {
		val r = solidRgba(8, 8, 255, 0, 0)
		val durable = ImageAsset(
			id = AssetId("durable_lip"),
			name = "Lip",
			folderId = AssetPool.GENERATED_FOLDER_ID,
			kind = AssetKind.BITMAP,
			origin = AssetOrigin.MODIFIER_DERIVED,
			pixels = DirectRasterPixelData(r),
			ephemeralPreview = false,
		)
		val ephemeral = ImageAsset(
			id = AssetId("generated:temp_tile"),
			name = "Temp",
			folderId = AssetPool.GENERATED_FOLDER_ID,
			kind = AssetKind.BITMAP,
			origin = AssetOrigin.MODIFIER_DERIVED,
			pixels = DirectRasterPixelData(r),
			ephemeralPreview = true,
		)
		val pool = AssetPool(assets = listOf(durable, ephemeral))
		val state = PSD2LiveState(
			analysis = PipelineAnalysis.lazyPreview(
				AssetBackedSourceArt(8, 8, pool, emptyList()),
				emptyList(),
				RigAnchors(
					io.github.psd2live.document.Bounds(0f, 0f, 8f, 8f),
					io.github.psd2live.document.Bounds(0f, 0f, 8f, 8f),
					io.github.psd2live.document.Bounds(0f, 0f, 8f, 8f),
					4f, 4f, 4f, 8f, 4f, 8f,
				),
				emptyList(),
			) { BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB_PRE) },
			assets = pool,
		)
		val captured = WorkspaceStateCodec.document(state)
		assertNotNull(captured.assets.asset("durable_lip"), "Durable MODIFIER_DERIVED asset must survive WorkspaceStateCodec.document")
		assertEquals(null, captured.assets.asset("generated:temp_tile"), "Ephemeral preview asset must be stripped from persisted document")
	}

	@Test
	fun modifierStackPsdImportPopulatesBaseSceneAndReopensWithoutLegacyMigrationPrompt() = runBlocking {
		val base = Characters.head(physics = false)
		val psdPath = temp.resolve("char.psd")
		Files.write(psdPath, PsdWriter.write(base.source))
		val previewBuilder = WorkspacePreviewBuilder()
		val runtime = WorkspaceRuntime<RigPreviewModel>(
			rebuild = { doc -> previewBuilder.build(doc) },
			rebuildFrom = { doc, prev -> previewBuilder.build(doc, prev) },
		)
		val importer = WorkspaceSourceImporter(runtime, build = { doc -> previewBuilder.build(doc) })
		val commit = importer.importPsd(
			path = psdPath,
			projectId = null,
			state = runtime.state.value.state,
			discardUnsaved = true,
			modifiers = WorkspaceInitialModifiers.RECOMMENDED,
		)
		val doc = commit.capture.document
		assertNotNull(doc.rigEdits.modifierStack)
		assertTrue(doc.scene.meshes.isNotEmpty(), "Modifier-stack PSD import must populate base authoritative SceneState")
		assertNotNull(doc.atlas.plan, "Modifier-stack PSD import must populate AtlasState.plan")

		val archive = temp.resolve("mod-project.psd2live")
		val store = WorkspaceStore(temp.resolve("store"))
		val rev = WorkspaceRevisions.of(doc)
		val history = WorkspaceHistoryTree(doc, rev, rev).state()
		ProjectRepository(writeHeadCache = false).save(
			ProjectSaveCapture("mod-proj", history, JsonObject(emptyMap()), psdPath, store),
			archive,
		)
		val report = ProjectMigrationGateway.inspectLegacyArchive(archive)
		assertFalse(report.needsConversion, "Newly imported & saved modifier-stack v3 project must not trigger migration: ${report.reasons}")
	}

	@Test
	fun buildPreviewFromSceneWithClassifiedLayersPreservesUntouchedDrawableAndAtlasIdentity() = runBlocking {
		val r1 = solidRgba(32, 32, 110, 50, 30)
		val r2 = solidRgba(32, 32, 30, 110, 190)
		val a1 = ImageAsset(AssetId("a1"), "Layer1", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(r1))
		val a2 = ImageAsset(AssetId("a2"), "Layer2", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(r2))
		val pool = AssetPool(assets = listOf(a1, a2))
		val rec1 = io.github.psd2live.document.asset.SceneLayerRecord(
			id = io.github.psd2live.document.art.LayerId("l1"),
			name = "Layer1",
			groupPath = "",
			assetId = a1.id,
			order = 0,
			bounds = io.github.psd2live.document.art.LayerBounds(0, 0, 32, 32),
		)
		val rec2 = io.github.psd2live.document.asset.SceneLayerRecord(
			id = io.github.psd2live.document.art.LayerId("l2"),
			name = "Layer2",
			groupPath = "",
			assetId = a2.id,
			order = 1,
			bounds = io.github.psd2live.document.art.LayerBounds(40, 0, 32, 32),
		)
		val m1 = ArtMeshNode(
			id = "m1",
			name = "Layer1",
			assetId = a1.id,
			layerId = "l1",
			restPositions = floatArrayOf(0f, 0f, 32f, 0f, 32f, 32f, 0f, 32f),
			assetUvs = floatArrayOf(0f, 0f, 32f, 0f, 32f, 32f, 0f, 32f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val m2 = ArtMeshNode(
			id = "m2",
			name = "Layer2",
			assetId = a2.id,
			layerId = "l2",
			restPositions = floatArrayOf(40f, 0f, 72f, 0f, 72f, 32f, 40f, 32f),
			assetUvs = floatArrayOf(0f, 0f, 32f, 0f, 32f, 32f, 0f, 32f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val scene = SceneState(
			canvasWidth = 128,
			canvasHeight = 128,
			meshes = listOf(m1, m2),
			layers = listOf(rec1, rec2),
		)
		val doc = WorkspaceDocument(
			source = AssetBackedSourceArt(128, 128, pool, listOf(rec1, rec2)),
			layerVisibility = emptyMap(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty,
			settings = JsonObject(emptyMap()),
			assets = pool,
			scene = scene,
			atlas = AtlasState(mode = AtlasMode.AUTO, config = AtlasPackConfig(pageSize = 256)),
		)
		val builder = WorkspacePreviewBuilder()
		val model1 = builder.build(doc)
		val d2Before = model1.rig.puppet.drawables.first { it.id.raw == "m2" }
		val pageBefore = model1.atlas.pages.single()

		val editedScene = SceneMutations.editMeshVertices(
			doc.scene,
			"m1",
			floatArrayOf(2f, 1f, 34f, 1f, 34f, 33f, 2f, 33f),
		)
		val model2 = builder.build(doc.withScene(editedScene), current = model1)
		val d2After = model2.rig.puppet.drawables.first { it.id.raw == "m2" }
		val pageAfter = model2.atlas.pages.single()

		assertSame(pageBefore, pageAfter, "Atlas page must stay identical across vertex edit on classified-layer scene")
		assertSame(d2Before, d2After, "Untouched Drawable must keep exact === identity across vertex edit even with classified layers")
		assertSame(d2Before.mesh!!.uvs, d2After.mesh!!.uvs, "Untouched mesh UVs must keep exact === identity for GPU VBO reuse")
	}

	@Test
	fun sceneStateMapperResolvesAssetIdsFromWrappedAssetBackedLayers() = runBlocking {
		// Regression guard: when WorkspaceSourceImporter appends derived layers (e.g. MouthLipLayer) by wrapping
		// AssetBackedSourceArt.layers inside WorkspaceSourceArt, SceneStateMapper.fromRig must still resolve every
		// AssetBackedSourceLayer's real AssetId + SceneLayerRecord rather than falling back to dangling layer IDs
		// that collapse all meshes into transparent 1x1 EMPTY_COLLAPSED islands.
		val r1 = solidRgba(40, 40, 180, 70, 50)
		val a1 = ImageAsset(AssetId("asset_deadbeef0001"), "Face", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(r1))
		val pool = AssetPool(assets = listOf(a1))
		val rec1 = io.github.psd2live.document.asset.SceneLayerRecord(
			id = io.github.psd2live.document.art.LayerId("lyid:10"),
			name = "Face",
			groupPath = "",
			assetId = a1.id,
			order = 0,
			bounds = io.github.psd2live.document.art.LayerBounds(10, 10, 50, 50),
		)
		val backed = AssetBackedSourceArt(128, 128, pool, listOf(rec1))
		val wrappedSource = io.github.psd2live.document.WorkspaceSourceArt(
			widthPx = backed.widthPx,
			heightPx = backed.heightPx,
			layers = backed.layers,
			groups = backed.groups,
		)
		val initialDoc = WorkspaceDocument(
			source = backed,
			layerVisibility = emptyMap(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty,
			settings = JsonObject(emptyMap()),
			assets = pool,
			scene = SceneState(
				canvasWidth = 128,
				canvasHeight = 128,
				meshes = listOf(
					ArtMeshNode(
						id = "ArtMeshFace",
						name = "Face",
						assetId = a1.id,
						layerId = "lyid:10",
						restPositions = floatArrayOf(10f, 10f, 50f, 10f, 50f, 50f, 10f, 50f),
						assetUvs = floatArrayOf(0f, 0f, 40f, 0f, 40f, 40f, 0f, 40f),
						indices = intArrayOf(0, 1, 2, 0, 2, 3),
					),
				),
				layers = listOf(rec1),
			),
			atlas = AtlasState(mode = AtlasMode.AUTO, config = AtlasPackConfig(pageSize = 256)),
		)
		val built = WorkspacePreviewBuilder().build(initialDoc)
		val remapped = io.github.psd2live.core.scene.SceneStateMapper.fromRig(
			rig = built.rig,
			source = wrappedSource,
			assets = pool,
			atlas = built.atlas,
		)
		val faceMesh = remapped.meshes.single { it.id == "ArtMeshFace" }
		assertEquals(a1.id, faceMesh.assetId, "Wrapped AssetBackedSourceLayer must preserve its authoritative AssetId")
		assertEquals(listOf(rec1), remapped.layers, "Wrapped AssetBackedSourceLayer must preserve SceneLayerRecords")

		val rebuilt = WorkspacePreviewBuilder().build(initialDoc.withScene(remapped))
		val img = rebuilt.atlas.pages.single().image
		val argb = (img.raster.dataBuffer as java.awt.image.DataBufferInt).data
		val opaque = argb.count { (it ushr 24) != 0 }
		assertTrue(opaque >= 1600, "Baked atlas page must contain the full opaque face pixels, got $opaque")
	}

	@Test
	fun builtRigOwnLayerIdByDrawableIdIsCachedAndReusesBackingMapWhenUnique() = runBlocking {
		val built = WorkspacePreviewBuilder().build(twoMeshSceneDoc())
		val rig = built.rig
		val first = rig.ownLayerIdByDrawableId
		val second = rig.ownLayerIdByDrawableId
		assertSame(first, second, "BuiltRig.ownLayerIdByDrawableId must be cached so hot loops and TargetCache hit by ===")
		assertSame(rig.layerIdByDrawableId, first, "Unique layerIdByDrawableId must be reused directly with zero extra allocation")

		val withDuplicates = rig.copy(
			layerIdByDrawableId = linkedMapOf(
				"d1" to "L1",
				"d2" to "L1",
				"d3" to "L2",
			),
		)
		val dupFirst = withDuplicates.ownLayerIdByDrawableId
		val dupSecond = withDuplicates.ownLayerIdByDrawableId
		assertSame(dupFirst, dupSecond, "Filtered ownLayerIdByDrawableId must also be cached across repeated reads")
		assertEquals(mapOf("d1" to "L1", "d3" to "L2"), dupFirst)
	}

	@Test
	fun rigModifierRasterAssetsAppendShrinksDedicatedModifierPages() = runBlocking {
		val built = WorkspacePreviewBuilder().build(twoMeshSceneDoc())
		val lipRaster = solidRgba(64, 32, 220, 80, 90)
		val lipAsset = ImageAsset(
			id = AssetId("mod_lip_test"),
			name = "MouthLip",
			folderId = AssetPool.GENERATED_FOLDER_ID,
			kind = AssetKind.BITMAP,
			origin = AssetOrigin.MODIFIER_DERIVED,
			pixels = DirectRasterPixelData(lipRaster),
		)
		val lipPool = AssetPool(assets = listOf(lipAsset))
		val lipRecord = io.github.psd2live.document.asset.SceneLayerRecord(
			id = io.github.psd2live.document.art.LayerId("mod_lip_layer"),
			name = "MouthLip",
			groupPath = "",
			assetId = lipAsset.id,
			order = 10,
			bounds = io.github.psd2live.document.art.LayerBounds(0, 0, 64, 32),
		)
		val lipLayer = AssetBackedSourceArt(128, 128, lipPool, listOf(lipRecord)).layers.single()
		val classified = LayerClassifier.classify(lipLayer, alphaThreshold = 10)
		val baseConfig = PipelineConfig()
		val config = baseConfig.copy(
			atlas = baseConfig.atlas.copy(
				config = AtlasPackConfig(pageSize = 4096, shrinkTailPage = false),
			),
		)
		val appended = io.github.psd2live.core.modifier.RigModifierRasterAssets.append(
			base = built.atlas,
			assets = listOf(classified),
			config = config,
		)
		assertEquals(built.atlas.pages.size + 1, appended.pages.size)
		assertSame(built.atlas.pages[0], appended.pages[0], "Base atlas page must stay identical when appending modifier pages")
		val modifierPage = appended.pages.last()
		assertTrue(
			modifierPage.width <= 256 && modifierPage.height <= 256,
			"Dedicated modifier raster page must shrink tightly instead of allocating 4096x4096, got ${modifierPage.width}x${modifierPage.height}",
		)
	}

	@Test
	fun motionClipsSampleIntoMatchesSampleAllAcrossLinearBezierAndSteppedCurves() {
		val clip = io.github.psd2live.algorithms.motion.MotionClip(
			id = "clip_test",
			name = "Test",
			duration = 2.0f,
			loop = true,
			curves = listOf(
				io.github.psd2live.algorithms.motion.MotionCurve(
					parameterId = "ParamAngleX",
					keys = listOf(
						io.github.psd2live.algorithms.motion.MotionKey(
							time = 0.0f,
							value = -10.0f,
							interpolation = io.github.psd2live.algorithms.motion.MotionInterpolation.BEZIER,
							outHandle = io.github.psd2live.algorithms.motion.MotionHandle(0.3f, 8.0f),
						),
						io.github.psd2live.algorithms.motion.MotionKey(
							time = 0.8f,
							value = 12.0f,
							interpolation = io.github.psd2live.algorithms.motion.MotionInterpolation.LINEAR,
							inHandle = io.github.psd2live.algorithms.motion.MotionHandle(0.2f, -4.0f),
						),
						io.github.psd2live.algorithms.motion.MotionKey(
							time = 1.4f,
							value = -4.0f,
							interpolation = io.github.psd2live.algorithms.motion.MotionInterpolation.STEPPED,
						),
						io.github.psd2live.algorithms.motion.MotionKey(
							time = 2.0f,
							value = -10.0f,
							interpolation = io.github.psd2live.algorithms.motion.MotionInterpolation.LINEAR,
						),
					),
				),
			),
		)
		val times = doubleArrayOf(-0.5, 0.0, 0.15, 0.4, 0.799, 0.8, 1.1, 1.399, 1.4, 1.9, 2.0, 2.5)
		val out = HashMap<io.github.psd2live.rig.model.ParameterId, Float>(4)
		for (t in times) {
			out.clear()
			MotionClips.sampleInto(clip, t, loop = true, out = out)
			val expected = MotionClips.sampleAll(clip, t, loop = true)
			assertEquals(expected.keys, out.keys)
			for ((k, v) in expected) {
				assertEquals(v, out.getValue(k), 1e-6f, "Mismatch at t=$t for $k")
			}
		}
	}

	@Test
	fun physicsEngineStepIntoArrayMatchesMapStepBitForBit() {
		val base = Characters.head(physics = true).source
		val psd = temp.resolve("physics_parity.psd").toAbsolutePath()
		Files.write(psd, PsdWriter.write(base))
		val builder = WorkspacePreviewBuilder()
		val runtime = WorkspaceRuntime<RigPreviewModel>(
			rebuild = { doc -> builder.build(doc) },
			rebuildFrom = { doc, prev -> builder.build(doc, prev) },
		)
		val importer = WorkspaceSourceImporter(runtime, build = { doc -> builder.build(doc) })
		val commit = runBlocking {
			importer.importPsd(
				path = psd,
				projectId = null,
				state = runtime.state.value.state,
				discardUnsaved = true,
				modifiers = WorkspaceInitialModifiers.RECOMMENDED,
			)
		}
		val model = commit.capture.model
		val groups = PhysicsCatalog.active(model)
		val ranges = PhysicsEngine.ranges(io.github.psd2live.rig.model.RigIrMapper.parametersToIr(model.rig.puppet.parameters))
		val fps = model.config.rigEdits.physicsFps.toFloat()
		val engMap = PhysicsEngine(groups, ranges, fps)
		val engArr = PhysicsEngine(groups, ranges, fps)

		val names = engArr.touchedParameterNames
		val inputArr = FloatArray(names.size)
		val outArr = FloatArray(names.size)
		val outWritten = BooleanArray(names.size)
		val keys = Array(names.size) { io.github.psd2live.rig.model.ParameterId(names[it]) }
		val indexByRaw = names.withIndex().associate { it.value to it.index }

		for (step in 0 until 40) {
			val angleX = kotlin.math.sin(step * 0.25).toFloat() * 25f
			val angleY = kotlin.math.cos(step * 0.2).toFloat() * 15f
			val mapInputs = mapOf("ParamAngleX" to angleX, "ParamAngleY" to angleY)
			val expected = engMap.step(mapInputs, 1f / 60f)

			for (i in names.indices) {
				inputArr[i] = mapInputs[names[i]] ?: engArr.defaultValueAt(i)
			}
			engArr.stepIntoArray(inputArr, 1f / 60f, outArr, outWritten)

			val pfm = io.github.psd2live.rig.model.ParameterFloatMap(keys, outArr.copyOf(), indexByRaw)
			for ((paramName, expVal) in expected) {
				val slot = requireNotNull(indexByRaw[paramName]) { "Missing physics output slot for $paramName" }
				assertTrue(outWritten[slot], "Expected output slot $paramName to be written at step $step")
				assertEquals(expVal, outArr[slot], 0f, "Bit-exact mismatch for $paramName at step $step")
				assertEquals(expVal, pfm.getFloatOrNaN(io.github.psd2live.rig.model.ParameterId(paramName)), 0f)
			}
		}
	}

	@Test
	fun modifierDerivedMouthLipRastersPackIntoUnifiedAtlasAndModifierApplySucceeds() = runBlocking {
		val base = Characters.head(physics = true).source
		val mw = 96
		val mh = 64
		val mRgba = ByteArray(mw * mh * 4)
		var mp = 0
		for (y in 0 until mh) {
			for (x in 0 until mw) {
				val dx = (x - mw / 2f) / (mw * 0.42f)
				val dy = (y - mh / 2f) / (mh * 0.38f)
				val inside = dx * dx + dy * dy <= 1f
				mRgba[mp++] = 180.toByte()
				mRgba[mp++] = 60.toByte()
				mRgba[mp++] = 70.toByte()
				mRgba[mp++] = if (inside) 255.toByte() else 0
			}
		}
		val mouthLayer = io.github.psd2live.document.WorkspaceSourceLayer(
			id = io.github.psd2live.document.art.LayerId("mouth_open_layer"),
			name = "mouth open",
			groupPath = "Face",
			kind = io.github.psd2live.document.art.SourceLayerKind.Raster,
			visible = true,
			order = 99,
			bounds = io.github.psd2live.document.art.LayerBounds(base.widthPx / 2 - mw / 2, base.heightPx / 2 + 40, mw, mh),
			opacity = 1f,
			clipped = false,
			blend = io.github.psd2live.document.art.LayerBlend.Normal,
			channelMask = io.github.psd2live.document.art.ChannelMask.ALL,
			raster = LayerRaster(mw, mh, mRgba),
			sourceAssetId = null,
			sourceSpatialReferenceId = null,
			derived = false,
		)
		val combined = io.github.psd2live.document.WorkspaceSourceArt(base.widthPx, base.heightPx, base.layers + mouthLayer, base.groups)
		val psd = temp.resolve("mouth_lips_unified.psd").toAbsolutePath()
		Files.write(psd, PsdWriter.write(combined))

		val builder = WorkspacePreviewBuilder()
		val runtime = WorkspaceRuntime<RigPreviewModel>(
			rebuild = { doc -> builder.build(doc) },
			rebuildFrom = { doc, prev -> builder.build(doc, prev) },
		)
		val importer = WorkspaceSourceImporter(runtime, build = { doc -> builder.build(doc) })
		val commit = importer.importPsd(
			path = psd,
			projectId = null,
			state = runtime.state.value.state,
			discardUnsaved = true,
			modifiers = WorkspaceInitialModifiers.RECOMMENDED,
		)
		val doc = commit.capture.document
		val stack = io.github.psd2live.core.modifier.RigModifierStack.fromJson(requireNotNull(doc.rigEdits.modifierStack))
		val mouthMod = requireNotNull(stack.instances.firstOrNull { it.type == "mouth" })
		val updatedCfg = JsonObject(
			mouthMod.config + ("outline" to kotlinx.serialization.json.JsonPrimitive(true)) +
				("thickness" to kotlinx.serialization.json.JsonPrimitive(2.0f)),
		)
		val nextStack = stack.copy(instances = stack.instances.map { if (it.id == mouthMod.id) it.copy(config = updatedCfg) else it })
		val docWithLips = doc.copy(rigEdits = doc.rigEdits.copy(modifierStack = nextStack.toJson()))
		val modelWithLips = builder.build(docWithLips, commit.capture.model)

		assertTrue(modelWithLips.rig.modifierRasterAssets.size >= 2, "Expected MouthLipLayer derived rasters")
		assertEquals(
			1,
			modelWithLips.atlas.pages.size,
			"Modifier-derived MouthLipLayer rasters must pack into the unified main atlas instead of spawning tail pages",
		)

		val prefixApplied = io.github.psd2live.application.WorkspaceModifierEdits.apply(
			io.github.psd2live.application.WorkspaceDocumentOperation(
				"modifier_apply",
				kotlinx.serialization.json.buildJsonObject {
					put("id", kotlinx.serialization.json.JsonPrimitive(mouthMod.id))
					put("scope", kotlinx.serialization.json.JsonPrimitive("prefix"))
				},
			),
			docWithLips,
			modelWithLips,
		)
		assertTrue(prefixApplied.assets.assets.size > docWithLips.assets.assets.size, "Applied derived rasters must be ingested into AssetPool")

		val lastEnabled = requireNotNull(nextStack.instances.lastOrNull { it.enabled })
		val fullApplied = io.github.psd2live.application.WorkspaceModifierEdits.apply(
			io.github.psd2live.application.WorkspaceDocumentOperation(
				"modifier_apply",
				kotlinx.serialization.json.buildJsonObject {
					put("id", kotlinx.serialization.json.JsonPrimitive(lastEnabled.id))
					put("scope", kotlinx.serialization.json.JsonPrimitive("prefix"))
				},
			),
			docWithLips,
			modelWithLips,
		)
		assertEquals(0, io.github.psd2live.core.modifier.RigModifierStack.fromJson(requireNotNull(fullApplied.rigEdits.modifierStack)).instances.size)
	}

	@Test
	fun modifierApplyPrefixBeforeAndThroughRecommendedPresetStacks() = runBlocking {
		val temp = Files.createTempDirectory("psd2live-apply-prefix-preset")
		try {
			val base = Characters.head(physics = true).source
			val mw = 120; val mh = 80
			val mRgba = ByteArray(mw * mh * 4)
			var mp = 0
			for (y in 0 until mh) {
				for (x in 0 until mw) {
					val dx = (x - mw / 2f) / (mw * 0.42f)
					val dy = (y - mh / 2f) / (mh * 0.38f)
					val inside = dx * dx + dy * dy <= 1f
					mRgba[mp++] = (160 + (x * 40 / mw)).toByte()
					mRgba[mp++] = (50 + (y * 30 / mh)).toByte()
					mRgba[mp++] = 70.toByte()
					mRgba[mp++] = if (inside) 255.toByte() else 0
				}
			}
			val mouthLayer = io.github.psd2live.document.WorkspaceSourceLayer(
				id = io.github.psd2live.document.art.LayerId("mouth_open_layer"),
				name = "mouth open",
				groupPath = "Face",
				kind = io.github.psd2live.document.art.SourceLayerKind.Raster,
				visible = true,
				order = 99,
				bounds = io.github.psd2live.document.art.LayerBounds(base.widthPx / 2 - mw / 2, base.heightPx / 2 + 40, mw, mh),
				opacity = 1f,
				clipped = false,
				blend = io.github.psd2live.document.art.LayerBlend.Normal,
				channelMask = io.github.psd2live.document.art.ChannelMask.ALL,
				raster = LayerRaster(mw, mh, mRgba),
				sourceAssetId = null,
				sourceSpatialReferenceId = null,
				derived = false,
			)
			val combined = io.github.psd2live.document.WorkspaceSourceArt(base.widthPx, base.heightPx, base.layers + mouthLayer, base.groups)
			val psd = temp.resolve("recommended_prefix_apply.psd").toAbsolutePath()
			Files.write(psd, PsdWriter.write(combined))

			val builder = WorkspacePreviewBuilder()
			val runtime = WorkspaceRuntime<RigPreviewModel>(
				rebuild = { doc -> builder.build(doc) },
				rebuildFrom = { doc, prev -> builder.build(doc, prev) },
			)
			val importer = WorkspaceSourceImporter(runtime, build = { doc -> builder.build(doc) })
			val commit = importer.importPsd(
				path = psd,
				projectId = null,
				state = runtime.state.value.state,
				discardUnsaved = true,
				modifiers = WorkspaceInitialModifiers.RECOMMENDED,
			)
			val baseDoc = commit.capture.document
			val stack = io.github.psd2live.core.modifier.RigModifierStack.fromJson(requireNotNull(baseDoc.rigEdits.modifierStack))
			// Enable mouth outline so repackUnified runs alongside the full recommended stack.
			val updatedStack = stack.copy(
				instances = stack.instances.map { inst ->
					if (inst.type == "mouth") inst.copy(config = JsonObject(inst.config + ("outline" to kotlinx.serialization.json.JsonPrimitive(true))))
					else inst
				},
			)
			val doc = baseDoc.copy(rigEdits = baseDoc.rigEdits.copy(modifierStack = updatedStack.toJson()))
			val model = builder.build(doc, commit.capture.model)
			val enabled = updatedStack.instances.filter { it.enabled }
			assertTrue(enabled.size >= 3, "Expected multi-stage recommended modifier stack")
			val targets = listOfNotNull(
				enabled.first(),
				enabled.firstOrNull { it.type == "eye" },
				enabled.firstOrNull { it.type == "mouth" },
				enabled.last(),
			).distinctBy { it.id }
			for (target in targets) {
				val applied = io.github.psd2live.application.WorkspaceModifierEdits.apply(
					io.github.psd2live.application.WorkspaceDocumentOperation(
						"modifier_apply",
						kotlinx.serialization.json.buildJsonObject {
							put("id", kotlinx.serialization.json.JsonPrimitive(target.id))
							put("scope", kotlinx.serialization.json.JsonPrimitive("prefix"))
						},
					),
					doc,
					model,
				)
				val remaining = io.github.psd2live.core.modifier.RigModifierStack.fromJson(requireNotNull(applied.rigEdits.modifierStack))
				assertTrue(remaining.instances.none { it.id == target.id }, "Applied modifier ${target.id} must be removed from stack")
			}
		} finally {
			temp.toFile().deleteRecursively()
		}
	}

	@Test
	fun directSourceRenderBindingProjectsAssetUvsAndReusesResidentImages() = runBlocking {
		val builder = WorkspacePreviewBuilder()
		val doc1 = twoMeshSceneDoc()
		val p1 = builder.build(doc1)
		val binding1 = p1.toDirectSourceRenderBinding()
		assertTrue(binding1.snapshot.atlasPages.size >= p1.atlas.pages.size)
		for (drawable in binding1.snapshot.drawables) {
			val mesh = requireNotNull(drawable.mesh)
			for (uv in mesh.uvs) {
				assertTrue(uv in -0.05f..1.05f, "Direct-source UV must be normalized to asset space, got $uv")
			}
		}

		// Non-pixel edit (drawOrder) must keep identical premultiplied BufferedImage instances for zero VRAM re-upload.
		val doc2 = doc1.withScene(doc1.scene.updateMesh("m1") { it.copy(drawOrder = 720f) })
		val p2 = builder.build(doc2, p1)
		val binding2 = p2.toDirectSourceRenderBinding()
		assertEquals(binding1.snapshot.atlasPages.size, binding2.snapshot.atlasPages.size)
		for (i in binding1.snapshot.atlasPages.indices) {
			assertSame(
				binding1.snapshot.atlasPages[i],
				binding2.snapshot.atlasPages[i],
				"Direct-source image at slot $i must keep identical BufferedImage instance across non-pixel edits",
			)
		}
	}

	@Test
	fun artMeshThumbnailTightSubCropFallbackRendersVisiblePixelsWithoutFullPageCopy() = runBlocking {
		val builder = WorkspacePreviewBuilder()
		val doc = twoMeshSceneDoc()
		val model = builder.build(doc)
		val drawable = model.rig.puppet.drawables.first()
		val req = requireNotNull(io.github.psd2live.ui.components.ArtMeshThumbnailCache.buildRequest(model, drawable, 32))
		val outcome = io.github.psd2live.ui.components.ArtMeshThumbnailCache.renderSynchronously(req)
		assertTrue(outcome is io.github.psd2live.ui.components.ArtMeshThumbOutcome.Ready, "Expected ready thumbnail, got $outcome")
		val skia = outcome.image.asSkiaBitmap()
		assertEquals(32, skia.width)
		assertEquals(32, skia.height)
		var opaque = 0
		for (y in 0 until skia.height) {
			for (x in 0 until skia.width) {
				if ((skia.getColor(x, y) ushr 24) > 0) opaque++
			}
		}
		assertTrue(opaque > 0, "Expected visible pixels in tight-UV ArtMesh thumbnail fallback")
	}

	@Test
	fun parameterFloatMapMergeClampedAndLivePoseChannelFastPathMatchMapSemantics() {
		val params = List(200) { i ->
			io.github.psd2live.rig.model.Parameter(
				id = io.github.psd2live.rig.model.ParameterId("ParamTest_$i"),
				name = "Test $i",
				min = -30f,
				max = 30f,
				default = 0f,
			)
		}
		val keys = Array(params.size) { params[it].id }
		val indexByRaw = params.withIndex().associate { it.value.id.raw to it.index }
		val baseVals = FloatArray(params.size) { (it % 11 - 5).toFloat() }
		val baseMap = io.github.psd2live.rig.model.ParameterFloatMap(keys, baseVals, indexByRaw)

		val ovKeys = Array(50) { params[it * 3].id }
		val ovIndex = ovKeys.withIndex().associate { it.value.raw to it.index }
		val ovVals = FloatArray(50) { idx -> if (idx % 2 == 0) 45f else -45f } // intentionally out of [-30, 30]
		val ovMap = io.github.psd2live.rig.model.ParameterFloatMap(ovKeys, ovVals, ovIndex)

		val merged = requireNotNull(io.github.psd2live.rig.model.ParameterFloatMap.mergeClamped(baseMap, ovMap, params))
		assertEquals(params.size, merged.size)
		assertTrue(merged.coversAll(baseMap))
		assertTrue(merged.coversAll(ovMap))
		for (i in 0 until 50) {
			val targetId = params[i * 3].id
			val expected = if (i % 2 == 0) 30f else -30f
			assertEquals(expected, merged.getFloatOrNaN(targetId), 0f)
		}

		// Verify LivePoseChannel fast-path reads ParameterFloatMap slots identically to Map.
		val channel = io.github.psd2live.ui.state.LivePoseChannel()
		channel.syncParameters(params)
		channel.publishLivePose(merged)
		assertTrue(channel.liveActive)
		val v0 = channel.liveVersion
		for (i in params.indices) {
			val slot = channel.slotOf(params[i].id)
			assertEquals(merged.valuesArray[i], channel.readValueAtSlot(slot, params[i].id, -999f), 0f)
		}
		// Second frame with same keyArray exercises cached IntArray slot map with zero HashMap lookups.
		val nextVals = merged.valuesArray.copyOf().also { it[0] = 12.5f }
		val nextMap = io.github.psd2live.rig.model.ParameterFloatMap(keys, nextVals, indexByRaw)
		assertFalse(nextMap == merged)
		channel.publishLivePose(nextMap)
		assertEquals(v0 + 1, channel.liveVersion)
		assertEquals(12.5f, channel.readValueAtSlot(channel.slotOf(params[0].id), params[0].id, -999f), 0f)
	}
}
