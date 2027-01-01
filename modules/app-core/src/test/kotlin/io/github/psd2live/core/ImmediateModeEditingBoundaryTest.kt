/**
 * Contract tests for immediate-mode editing boundaries across painting, mesh rebuilds,
 * deformer edits, reference expansion, and atlas UV decoupling.
 */
package io.github.psd2live.core

import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceMaterialEdits
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.core.paint.AssetPaintDab
import io.github.psd2live.core.paint.AssetPaintEngine
import io.github.psd2live.core.paint.PaintReferenceRect
import io.github.psd2live.core.scene.SceneMutations
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.LayerTransform
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.asset.SceneLayerRecord
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasRotationMode
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.SceneKeyformEntry
import io.github.psd2live.document.scene.SceneKeyformTargetKind
import io.github.psd2live.document.scene.SceneReferenceNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.SceneVertexGroupNode
import io.github.psd2live.format.compile.FrameSpec
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.config
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * DoD Gate 4 verification: Immediate-Mode boundary contracts for Painting, Mesh edits,
 * Explicit Mesh Rebuild, Deformer edits, and Atlas UV decoupling.
 */
class ImmediateModeEditingBoundaryTest {
	@TempDir
	lateinit var temp: Path
	private fun solidRaster(w: Int, h: Int, r: Int, g: Int, b: Int, a: Int = 255): LayerRaster {
		val rgba = ByteArray(w * h * 4)
		for (i in 0 until w * h) {
			rgba[i * 4] = r.toByte()
			rgba[i * 4 + 1] = g.toByte()
			rgba[i * 4 + 2] = b.toByte()
			rgba[i * 4 + 3] = a.toByte()
		}
		return LayerRaster(w, h, rgba)
	}

	private fun quadMesh(id: String, assetId: AssetId, layerId: String, x0: Float, y0: Float, w: Float, h: Float, u0: Float, v0: Float, uw: Float, vh: Float): ArtMeshNode =
		ArtMeshNode(
			id = id,
			name = id,
			assetId = assetId,
			layerId = layerId,
			restPositions = floatArrayOf(x0, y0, x0 + w, y0, x0 + w, y0 + h, x0, y0 + h),
			assetUvs = floatArrayOf(u0, v0, u0 + uw, v0, u0 + uw, v0 + vh, u0, v0 + vh),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)

	@Test
	fun paintOutsideMeshContourNeverSpawnsLayersOrRebuildsMeshAndReportsExactOverflowBounds() = runBlocking<Unit> {
		val base = WorkspaceMaterialEdits.addLinked(Characters.head(false), "head.psd")
		val model = WorkspacePreviewBuilder().build(base)

		// Create a 32x32 transparent asset with a 12x12 opaque patch in [4..16, 4..16].
		val rgba = ByteArray(32 * 32 * 4)
		for (y in 4 until 16) for (x in 4 until 16) {
			val o = (y * 32 + x) * 4
			rgba[o] = 60.toByte(); rgba[o + 1] = 120.toByte(); rgba[o + 2] = 220.toByte(); rgba[o + 3] = 255.toByte()
		}
		val assetId = AssetId("patch_asset")
		val withAsset = base.withAssets(
			base.assets.putAsset(
				ImageAsset(
					id = assetId,
					name = "Patch",
					folderId = null,
					kind = AssetKind.BITMAP,
					origin = AssetOrigin.USER_IMPORT,
					pixels = DirectRasterPixelData(LayerRaster(32, 32, rgba)),
				),
			),
		)
		val doc = WorkspaceMaterialEdits.place(withAsset, model, assetId.raw, LayerCanvasRect(10f, 10f, 32f, 32f), null, "patch_layer")
		val backed = doc.source as AssetBackedSourceArt

		// Target mesh only covers [4..16, 4..16] inside the 32x32 asset.
		val mesh = quadMesh("mesh_patch", assetId, "patch_layer", 14f, 14f, 12f, 12f, 4f, 4f, 12f, 12f)
		val keyform = SceneKeyformEntry(
			targetKind = SceneKeyformTargetKind.MESH,
			targetId = "mesh_patch",
			coordinate = mapOf("ParamAngleX" to 30f),
			vertexDeltas = floatArrayOf(2f, 0f, 2f, 0f, 2f, 0f, 2f, 0f),
		)
		val scene = SceneState(canvasWidth = 64, canvasHeight = 64, meshes = listOf(mesh), keyforms = listOf(keyform))

		val beforeLayerCount = backed.records.size
		val beforeAssetCount = doc.assets.assets.size

		// Paint at (24, 24) with radius 3 — strictly outside the [4..16] mesh contour, inside the 32x32 asset!
		val result = AssetPaintEngine.paintAsset(
			assets = doc.assets,
			source = backed,
			scene = scene,
			assetId = assetId,
			dabs = listOf(AssetPaintDab(centerX = 24f, centerY = 24f, radius = 3f, r = 240, g = 40, b = 40, a = 255)),
			targetLayerId = "patch_layer",
			targetMeshId = "mesh_patch",
		)

		// Zero new layers, zero new assets, zero silent mesh/keyform mutations!
		assertEquals(beforeLayerCount, result.source.records.size, "Painting out of mesh contour must spawn 0 new layers")
		assertEquals(beforeAssetCount, result.assets.assets.size, "Painting out of mesh contour must create 0 new assets")
		assertEquals(mesh, result.scene.requireMesh("mesh_patch"), "Target mesh topology & positions must stay 0% changed")
		assertEquals(listOf(keyform), result.scene.keyforms, "Target mesh keyforms must stay 0% changed")
		assertNull(result.expansion)

		// Explicit overflow bounds are accurately reported for the UI prompt.
		val overflow = assertNotNull(result.meshOverflow, "Must report explicit overflow bounds when painting outside mesh triangles")
		assertTrue(overflow.overflowPixelCount > 0)
		assertTrue(overflow.assetMinX >= 20 && overflow.assetMaxX <= 28)
		assertTrue(overflow.assetMinY >= 20 && overflow.assetMaxY <= 28)
		assertEquals(10f + overflow.assetMinX, overflow.canvasLeft, 1e-3f)
		assertEquals(10f + overflow.assetMinY, overflow.canvasTop, 1e-3f)
	}

	@Test
	fun paintOutsideAssetBoundsExpandsLosslesslyAndShiftsAssetUvsAcrossAllReferencingMeshes() = runBlocking<Unit> {
		val base = WorkspaceMaterialEdits.addLinked(Characters.head(false), "head.psd")
		val model = WorkspacePreviewBuilder().build(base)

		val solid = solidRaster(16, 16, 30, 140, 200, 255)
		val originalBytes = solid.rgba.copyOf()
		val assetId = AssetId("shared_expand_asset")
		val withAsset = base.withAssets(
			base.assets.putAsset(
				ImageAsset(
					id = assetId,
					name = "SharedExpand",
					folderId = null,
					kind = AssetKind.BITMAP,
					origin = AssetOrigin.USER_IMPORT,
					pixels = DirectRasterPixelData(solid),
				),
			),
		)
		val d1 = WorkspaceMaterialEdits.place(withAsset, model, assetId.raw, LayerCanvasRect(16f, 16f, 16f, 16f), null, "inst_a")
		val d2 = WorkspaceMaterialEdits.place(d1, model, assetId.raw, LayerCanvasRect(40f, 16f, 16f, 16f), null, "inst_b")
		val backed = d2.source as AssetBackedSourceArt

		val meshA = quadMesh("mesh_a", assetId, "inst_a", 16f, 16f, 16f, 16f, 0f, 0f, 16f, 16f)
		val meshB = quadMesh("mesh_b", assetId, "inst_b", 40f, 16f, 16f, 16f, 0f, 0f, 16f, 16f)
		val scene = SceneState(canvasWidth = 64, canvasHeight = 64, meshes = listOf(meshA, meshB))

		// Paint at (-4, -3) with radius 2: extends 6px left and 5px top outside [0..16, 0..16], AND breaks solid color!
		val result = AssetPaintEngine.paintAsset(
			assets = d2.assets,
			source = backed,
			scene = scene,
			assetId = assetId,
			dabs = listOf(AssetPaintDab(centerX = -4f, centerY = -3f, radius = 2f, r = 250, g = 220, b = 30, a = 255)),
			targetLayerId = "inst_a",
			targetMeshId = "mesh_a",
		)

		val exp = assertNotNull(result.expansion, "Painting beyond asset bounds must expand asset canvas")
		assertEquals(6, exp.padLeft)
		assertEquals(5, exp.padTop)
		assertEquals(22, exp.newWidth)
		assertEquals(21, exp.newHeight)
		assertTrue(result.uncollapsedSolid, "Painting a different color on a uniform solid asset must trigger solid-island uncollapse")
		assertEquals(listOf("inst_a", "inst_b"), result.sharedLayerIds)
		assertEquals(listOf("mesh_a", "mesh_b"), result.sharedMeshIds)

		// Untouched original 16x16 region must be 100% byte-identical at (+padLeft, +padTop)!
		val expandedRaster = result.assets.require(assetId).raster
		for (y in 0 until 16) for (x in 0 until 16) {
			val srcOff = (y * 16 + x) * 4
			val dstOff = ((y + exp.padTop) * expandedRaster.width + (x + exp.padLeft)) * 4
			for (c in 0..3) {
				assertEquals(originalBytes[srcOff + c], expandedRaster.rgba[dstOff + c], "Untouched pixel ($x,$y) channel $c changed")
			}
		}

		// BOTH referencing meshes must keep exact restPositions while their assetUvs shift by (+6, +5)!
		for ((beforeMesh, afterId) in listOf(meshA to "mesh_a", meshB to "mesh_b")) {
			val afterMesh = result.scene.requireMesh(afterId)
			assertContentEquals(beforeMesh.restPositions, afterMesh.restPositions, "Canvas restPositions must remain bit-exact")
			for (i in beforeMesh.assetUvs.indices step 2) {
				assertEquals(beforeMesh.assetUvs[i] + 6f, afterMesh.assetUvs[i], 0f)
				assertEquals(beforeMesh.assetUvs[i + 1] + 5f, afterMesh.assetUvs[i + 1], 0f)
			}
		}
	}

	@Test
	fun explicitMeshRebuildAndVertexEditsMutateOnlyTargetMeshNotSharedSiblings() = runBlocking<Unit> {
		val base = WorkspaceMaterialEdits.addLinked(Characters.head(false), "head.psd")
		val model = WorkspacePreviewBuilder().build(base)
		val solid = solidRaster(24, 24, 180, 90, 210, 255)
		val assetId = AssetId("shared_mesh_asset")
		val withAsset = base.withAssets(
			base.assets.putAsset(
				ImageAsset(
					id = assetId,
					name = "SharedMesh",
					folderId = null,
					kind = AssetKind.BITMAP,
					origin = AssetOrigin.USER_IMPORT,
					pixels = DirectRasterPixelData(solid),
				),
			),
		)
		val d1 = WorkspaceMaterialEdits.place(withAsset, model, assetId.raw, LayerCanvasRect(4f, 4f, 24f, 24f), null, "mesh_layer_a")
		val d2 = WorkspaceMaterialEdits.place(d1, model, assetId.raw, LayerCanvasRect(34f, 4f, 24f, 24f), null, "mesh_layer_b")
		val backed = d2.source as AssetBackedSourceArt

		val meshA = quadMesh("mesh_a", assetId, "mesh_layer_a", 4f, 4f, 24f, 24f, 0f, 0f, 24f, 24f)
		val meshB = quadMesh("mesh_b", assetId, "mesh_layer_b", 34f, 4f, 24f, 24f, 0f, 0f, 24f, 24f)
		val kfA = SceneKeyformEntry(
			targetKind = SceneKeyformTargetKind.MESH,
			targetId = "mesh_a",
			coordinate = mapOf("ParamX" to 1f),
			vertexDeltas = floatArrayOf(5f, 0f, 5f, 0f, 5f, 0f, 5f, 0f),
		)
		val vgA = SceneVertexGroupNode("pin", "mesh_a", "pin", floatArrayOf(1f, 1f, 1f, 1f))
		val scene = SceneState(
			canvasWidth = 64,
			canvasHeight = 64,
			meshes = listOf(meshA, meshB),
			keyforms = listOf(kfA),
			vertexGroups = listOf(vgA),
		)

		// 1. Direct vertex edit on mesh_a does NOT affect mesh_b or asset pixels.
		val movedPos = meshA.restPositions.copyOf().also { it[0] += 1.5f }
		val afterVertex = SceneMutations.editMeshVertices(scene, "mesh_a", movedPos)
		assertEquals(meshB, afterVertex.requireMesh("mesh_b"), "Sibling mesh sharing assetId must stay 100% unchanged")
		assertEquals(meshA.restPositions[0] + 1.5f, afterVertex.requireMesh("mesh_a").restPositions[0], 0f)

		// 2. Explicit mesh rebuild on mesh_a changes mesh_a topology and preserves keyform/weight projection, while mesh_b stays 0% changed.
		val layerA = backed.layers.single { it.id.raw == "mesh_layer_a" }
		val afterRebuild = SceneMutations.rebuildMeshFromAsset(
			scene = afterVertex,
			assets = d2.assets,
			meshId = "mesh_a",
			layer = layerA,
			settings = MeshSettings(maxEdgeDistance = 8f, interiorDensity = 8f),
		)
		val rebuiltA = afterRebuild.requireMesh("mesh_a")
		assertNotEquals(meshA.vertexCount, rebuiltA.vertexCount, "Explicit rebuild must generate new mesh topology")
		assertEquals(meshB, afterRebuild.requireMesh("mesh_b"), "Explicit mesh rebuild must leave sibling mesh_b 100% untouched")

		val projectedKf = afterRebuild.keyforms.single { it.targetId == "mesh_a" }
		assertEquals(rebuiltA.restPositions.size, projectedKf.vertexDeltas!!.size)
		for (v in 0 until rebuiltA.vertexCount) {
			assertEquals(5f, projectedKf.vertexDeltas[v * 2], 0.1f, "Constant +5 X keyform delta must project accurately")
		}
		val projectedVg = afterRebuild.vertexGroups.single { it.meshId == "mesh_a" }
		assertEquals(rebuiltA.vertexCount, projectedVg.weights.size)
		assertTrue(projectedVg.weights.all { kotlin.math.abs(it - 1f) < 1e-3f })
	}

	@Test
	fun atlasRepackingAndBudgetChangesNeverMutateSceneStateAssetUvsOrRestPositions() = runBlocking<Unit> {
		val baseDoc = WorkspaceMaterialEdits.addLinked(Characters.head(false), "head.psd")
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
		val initialPreview = pipeline.buildPreview(baseDoc.source, baseDoc.config())
		val initialScene = SceneStateMapper.fromRig(initialPreview.rig, baseDoc.source, baseDoc.assets, initialPreview.atlas)
		assertTrue(initialScene.meshes.isNotEmpty())

		val configA = AtlasPackConfig(pageSize = 512, maxPages = 2, safetyMarginPx = 2, rotationMode = AtlasRotationMode.NONE)
		val (planA, _) = AtlasEngine.solve(baseDoc.assets, initialScene.meshes, configA, AtlasMode.AUTO)
		val docA = baseDoc.copy(
			scene = initialScene,
			atlas = AtlasState(mode = AtlasMode.AUTO, config = configA, plan = planA),
		)

		val snapshotsBefore = docA.scene.meshes.map { it.id to (it.restPositions.copyOf() to it.assetUvs.copyOf()) }
		val width = docA.source.widthPx
		val height = docA.source.heightPx
		val (_, atlasOutA) = pipeline.buildPreviewFromScene(docA.assets, docA.scene, docA.atlas, docA.rigEdits, docA.config())
		val frameBefore = IrFrameRenderer.open(
			RigIrCompiler.compileScene(docA.assets, docA.scene, atlasOutA, docA.rigEdits, docA.config()),
			false,
		).use { it.render(emptyMap(), 0f, FrameSpec(0f, 0f, width.toFloat(), height.toFloat(), width, height)).argb }

		// Live WorkspaceHost proof: repack/resize/rotate AtlasState via real document commands!
		val presentation = HeadlessPresentation()
		WorkspaceHost(presentation, storeRoot = temp.resolve("gate4-host-store")).use { host ->
			presentation.attach(host)
			val modelA = WorkspacePreviewBuilder().build(docA)
			host.runtime.install(host.runtime.state.value.state, "gate4-proj", docA, modelA, discardUnsaved = true)

			val state0 = host.runtime.capture().state
			val budgetRes = host.applyDocumentEdits(
				state = state0,
				summary = "Resize atlas budget and enable 90-deg rotation",
				edits = listOf(
					WorkspaceDocumentOperation(
						"atlas_set_budget",
						buildJsonObject {
							put("state", state0)
							put("page_size", 256)
							put("max_pages", 4)
							put("padding", 6)
							put("rotation_mode", "ORTHOGONAL_90")
						},
					),
				),
				author = MutationAuthor.USER,
			)
			assertTrue(budgetRes.applied)

			val state1 = host.runtime.capture().state
			host.applyDocumentEdits(
				state = state1,
				summary = "Explicit atlas repack",
				edits = listOf(
					WorkspaceDocumentOperation(
						"atlas_pack",
						buildJsonObject {
							put("state", state1)
						},
					),
				),
				author = MutationAuthor.USER,
			)

			val docAfter = host.runtime.capture().document
			assertEquals(256, docAfter.atlas.config.pageSize)
			assertEquals(6, docAfter.atlas.config.safetyMarginPx)
			assertNotNull(docAfter.atlas.plan)

			// Every single ArtMeshNode in document.scene MUST have bit-identical restPositions AND assetUvs!
			for ((id, pair) in snapshotsBefore) {
				val after = docAfter.scene.requireMesh(id)
				assertContentEquals(pair.first, after.restPositions, "restPositions of $id must stay bit-exact across WorkspaceHost atlas repacks")
				assertContentEquals(pair.second, after.assetUvs, "assetUvs of $id must stay bit-exact across WorkspaceHost atlas repacks")
			}

			// Compiling & rendering through RigIrCompiler.compileScene after atlas repack must produce visually identical pixels!
			val (_, atlasOutAfter) = pipeline.buildPreviewFromScene(
				docAfter.assets,
				docAfter.scene,
				docAfter.atlas,
				docAfter.rigEdits,
				docAfter.config(),
			)
			val frameAfter = IrFrameRenderer.open(
				RigIrCompiler.compileScene(docAfter.assets, docAfter.scene, atlasOutAfter, docAfter.rigEdits, docAfter.config()),
				false,
			).use { it.render(emptyMap(), 0f, FrameSpec(0f, 0f, width.toFloat(), height.toFloat(), width, height)).argb }
			assertEquals(frameBefore.size, frameAfter.size)
			var totalDiff = 0L
			for (p in frameBefore.indices) {
				val a0 = (frameBefore[p] ushr 24) and 0xFF
				val a1 = (frameAfter[p] ushr 24) and 0xFF
				totalDiff += abs(a0 - a1) +
					abs((((frameBefore[p] ushr 16) and 0xFF) * a0) / 255 - (((frameAfter[p] ushr 16) and 0xFF) * a1) / 255) +
					abs((((frameBefore[p] ushr 8) and 0xFF) * a0) / 255 - (((frameAfter[p] ushr 8) and 0xFF) * a1) / 255) +
					abs(((frameBefore[p] and 0xFF) * a0) / 255 - ((frameAfter[p] and 0xFF) * a1) / 255)
			}
			val meanErr = totalDiff.toDouble() / (frameBefore.size * 4.0)
			assertTrue(meanErr < 0.5, "Rendered frame after atlas repack drifted (mean error $meanErr / 255)")
		}
	}

	@Test
	fun uniformSolidCheckDistinguishesSolidFromTransparentSilhouette() {
		assertTrue(AssetPaintEngine.isUniformSolidColor(solidRaster(16, 16, 200, 40, 40, 255)))
		assertTrue(AssetPaintEngine.isUniformSolidColor(solidRaster(16, 16, 0, 0, 0, 0)))

		// A flat-colored opaque shape on a transparent background is a silhouette, NOT a uniform solid color!
		val silhouette = ByteArray(16 * 16 * 4)
		for (y in 4 until 12) for (x in 4 until 12) {
			val o = (y * 16 + x) * 4
			silhouette[o] = 200.toByte()
			silhouette[o + 1] = 40.toByte()
			silhouette[o + 2] = 40.toByte()
			silhouette[o + 3] = 255.toByte()
		}
		assertFalse(
			AssetPaintEngine.isUniformSolidColor(LayerRaster(16, 16, silhouette)),
			"Mixed transparent + flat opaque pixels form a silhouette and must NOT be classified as uniform solid color",
		)
	}

	@Test
	fun assetExpansionShiftsReferenceOverlayRectsAndRotatedLayerOverflowReportsAccurateCanvasBounds() = runBlocking<Unit> {
		val base = WorkspaceMaterialEdits.addLinked(Characters.head(false), "head.psd")
		val assetId = AssetId("ref_and_rot_asset")
		val solid = solidRaster(16, 16, 50, 120, 200, 255)
		val pool = base.assets.putAsset(
			ImageAsset(assetId, "RefAndRot", null, AssetKind.BITMAP, AssetOrigin.USER_IMPORT, DirectRasterPixelData(solid)),
		)

		// 90-degree clockwise rotated layer around canvas center (100, 100):
		// frame rect is [92..108, 92..108] (16x16), rotated 90 deg CW around (100, 100): x' = 200 - y, y' = x.
		val rot90 = LayerTransform(a = 0f, b = 1f, c = -1f, d = 0f, e = 200f, f = 0f)
		val rotRecord = SceneLayerRecord(
			id = LayerId("rot_layer"),
			assetId = assetId,
			name = "RotLayer",
			order = 0,
			bounds = LayerBounds(92, 92, 16, 16),
			layerTransform = rot90,
		)
		val source = AssetBackedSourceArt(256, 256, pool, listOf(rotRecord))

		// Mesh only covers [0..8, 0..8] in asset space; pixels at (12, 2) are strictly outside the mesh!
		val mesh = quadMesh("mesh_rot", assetId, "rot_layer", 92f, 92f, 8f, 8f, 0f, 0f, 8f, 8f)
		val sceneRef = SceneReferenceNode(
			id = "ref_straight",
			assetId = assetId,
			rect = LayerCanvasRect(20f, 30f, 32f, 32f), // 2 canvas units per asset pixel
		)
		val extRotatedRef = PaintReferenceRect(
			id = "ref_rot90",
			assetId = assetId,
			rect = LayerCanvasRect(40f, 40f, 16f, 16f),
			rotationDeg = 90f,
		)
		val scene = SceneState(canvasWidth = 256, canvasHeight = 256, meshes = listOf(mesh), references = listOf(sceneRef))

		// 1. Paint at (-2, -1) with radius 1 -> expands padLeft=3, padTop=2, shifting BOTH sceneRef and extRotatedRef!
		val expanded = AssetPaintEngine.paintAsset(
			assets = pool,
			source = source,
			scene = scene,
			assetId = assetId,
			dabs = listOf(AssetPaintDab(centerX = -2f, centerY = -1f, radius = 1f, r = 255, g = 0, b = 0, a = 255)),
			targetLayerId = "rot_layer",
			targetMeshId = "mesh_rot",
			references = listOf(extRotatedRef),
		)
		val exp = assertNotNull(expanded.expansion)
		assertEquals(3, exp.padLeft)
		assertEquals(2, exp.padTop)

		val shiftedSceneRef = assertNotNull(expanded.scene.reference("ref_straight"))
		assertEquals(20f - 3f * 2f, shiftedSceneRef.rect.left, 1e-3f, "SceneReferenceNode.rect.left must shift by -padLeft*ux")
		assertEquals(30f - 2f * 2f, shiftedSceneRef.rect.top, 1e-3f, "SceneReferenceNode.rect.top must shift by -padTop*uy")
		assertEquals(19f * 2f, shiftedSceneRef.rect.width, 1e-3f)
		assertEquals(18f * 2f, shiftedSceneRef.rect.height, 1e-3f)

		val shiftedRotRef = assertNotNull(expanded.updatedReferenceRects["ref_rot90"])
		assertEquals(19f, shiftedRotRef.width, 1e-3f)
		assertEquals(18f, shiftedRotRef.height, 1e-3f)
		// Under 90 deg CW rotation, adding padLeft=3, padTop=2 shifts local center by (-1.5, -1.0) -> world center (+1.0, -1.5)!
		val oldCx = 48f; val oldCy = 48f
		val newCx = shiftedRotRef.left + shiftedRotRef.width * 0.5f
		val newCy = shiftedRotRef.top + shiftedRotRef.height * 0.5f
		assertEquals(oldCx + 1f, newCx, 1e-3f, "Rotated reference overlay center X must track rotated expansion")
		assertEquals(oldCy - 1.5f, newCy, 1e-3f, "Rotated reference overlay center Y must track rotated expansion")

		// 2. Paint a single pixel at (13, 2) inside the unexpanded 16x16 rotated layer -> frame (105..106, 94..95).
		//    Under rot90 (x' = 200 - y, y' = x): canvas X is [105..106], canvas Y is [105..106]!
		val rotOverflowResult = AssetPaintEngine.paintAsset(
			assets = pool,
			source = source,
			scene = scene,
			assetId = assetId,
			dabs = listOf(AssetPaintDab(centerX = 13.5f, centerY = 2.5f, radius = 0.4f, r = 255, g = 255, b = 0, a = 255)),
			targetLayerId = "rot_layer",
			targetMeshId = "mesh_rot",
		)
		val ov = assertNotNull(rotOverflowResult.meshOverflow)
		assertEquals(13, ov.assetMinX)
		assertEquals(14, ov.assetMaxX)
		assertEquals(2, ov.assetMinY)
		assertEquals(3, ov.assetMaxY)
		assertEquals(105f, ov.canvasLeft, 1e-3f, "Rotated overflow canvasLeft must reflect LayerTransform")
		assertEquals(106f, ov.canvasRight, 1e-3f, "Rotated overflow canvasRight must reflect LayerTransform")
		assertEquals(105f, ov.canvasTop, 1e-3f, "Rotated overflow canvasTop must reflect LayerTransform")
		assertEquals(106f, ov.canvasBottom, 1e-3f, "Rotated overflow canvasBottom must reflect LayerTransform")

		// 3. Unified single-channel partial pixel replacement auto-expands and shifts UVs + references with 0 silent mesh rebuild!
		val patch = solidRaster(4, 4, 240, 10, 10, 255)
		val patched = AssetPaintEngine.replaceAssetPixels(
			assets = pool,
			source = source,
			scene = scene,
			assetId = assetId,
			replacement = patch,
			fullReplace = false,
			patchOffsetX = -2,
			patchOffsetY = 0,
			targetLayerId = "rot_layer",
			targetMeshId = "mesh_rot",
		)
		assertEquals(2, patched.expansion!!.padLeft)
		assertEquals(18, patched.assets.require(assetId).width)
		assertContentEquals(mesh.restPositions, patched.scene.requireMesh("mesh_rot").restPositions)
		assertEquals(mesh.assetUvs[0] + 2f, patched.scene.requireMesh("mesh_rot").assetUvs[0], 0f)
		assertEquals(20f - 2f * 2f, patched.scene.reference("ref_straight")!!.rect.left, 1e-3f)
		assertNotNull(patched.meshOverflow)
	}
}
