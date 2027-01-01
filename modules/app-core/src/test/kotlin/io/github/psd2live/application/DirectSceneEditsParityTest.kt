/**
 * Verifies direct-scene edits match CanvasEdits parity across rotation handles,
 * mesh rest drags with preserve_image, and bound warp drags with blend shapes.
 */
package io.github.psd2live.application

import io.github.psd2live.core.CanvasEdits
import io.github.psd2live.core.IrFrameRenderer
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.ParameterKind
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
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.RotationDeformerNode
import io.github.psd2live.document.scene.SceneKeyformEntry
import io.github.psd2live.document.scene.SceneKeyformTargetKind
import io.github.psd2live.document.scene.SceneParameterNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.WarpDeformerNode
import io.github.psd2live.format.compile.FrameSpec
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.project.config
import io.github.psd2live.rig.model.BlendShapeBinding
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.WarpForm
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression suite for direct-scene `WorkspaceDocumentEdits.applyDirectSceneEdits` and `SceneMutations`
 * parity with `CanvasEdits`:
 * 1. Unbound rotation `[ox, oy, tx, ty]` handle edits (origin, angle, continuous unwrap, scale, `keep_scale`, `handleLength`).
 * 2. Mesh rest drags with `preserve_image = true` vs `false` on both fast-path (unbound) and fallback `preservedMeshes` (bound),
 *    verifying `assetUvs`, geometry, and rendered pixels.
 * 3. Bound warp rest drags shifting all bound keyforms & `blendShapes`, and honoring `preserve_image = true` child preservation.
 */
class DirectSceneEditsParityTest {
	@TempDir
	lateinit var temp: Path

	private fun gradientRaster(w: Int, h: Int): LayerRaster {
		val rgba = ByteArray(w * h * 4)
		for (y in 0 until h) {
			for (x in 0 until w) {
				val o = (y * w + x) * 4
				rgba[o] = ((x * 255) / (w - 1).coerceAtLeast(1)).toByte()
				rgba[o + 1] = ((y * 255) / (h - 1).coerceAtLeast(1)).toByte()
				rgba[o + 2] = ((((x + y) * 127) / (w + h - 2).coerceAtLeast(1)) + 60).toByte()
				rgba[o + 3] = 255.toByte()
			}
		}
		return LayerRaster(w, h, rgba)
	}

	private fun directSceneDoc(scene: SceneState, pool: AssetPool, layers: List<SceneLayerRecord>, withPlan: Boolean = true): WorkspaceDocument {
		val packConfig = AtlasPackConfig(pageSize = 256)
		val plan = if (withPlan && scene.meshes.isNotEmpty()) {
			AtlasEngine.solve(pool, scene.meshes, packConfig, AtlasMode.AUTO).first
		} else null
		return WorkspaceDocument(
			source = AssetBackedSourceArt(scene.canvasWidth, scene.canvasHeight, pool, layers),
			layerVisibility = emptyMap(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty,
			assets = pool,
			scene = scene,
			atlas = AtlasState(mode = AtlasMode.AUTO, config = packConfig, plan = plan),
		)
	}

	private fun roundTripSaveAndReload(doc: WorkspaceDocument, name: String): WorkspaceDocument = runBlocking {
		val archive = temp.resolve("$name.psd2live")
		val store = WorkspaceStore(temp.resolve("store-$name"))
		val rev = WorkspaceRevisions.of(doc)
		val history = WorkspaceHistoryTree(doc, rev, rev).state()
		val repo = ProjectRepository(writeHeadCache = false)
		repo.save(ProjectSaveCapture(name, history, JsonObject(emptyMap()), null, store), archive)
		repo.open(archive).use { it.history.head().snapshot }
	}

	private fun canvasGeomCmd(
		kind: String,
		id: String,
		points: FloatArray,
		key: Map<String, Float> = emptyMap(),
		pose: Map<String, Float>? = null,
		preserveImage: Boolean? = null,
		preserveChildren: Boolean? = null,
		keepScale: Boolean? = null,
	): JsonObject = buildJsonObject {
		put("op", "canvas_geometry")
		put("kind", kind)
		put("id", id)
		put("key", JsonObject(key.mapValues { JsonPrimitive(it.value) }))
		pose?.let { put("pose", JsonObject(it.mapValues { (k, v) -> JsonPrimitive(v) })) }
		preserveImage?.let { put("preserve_image", it) }
		preserveChildren?.let { put("preserve_children", it) }
		keepScale?.let { put("keep_scale", it) }
		put("points", JsonArray(points.map(::JsonPrimitive)))
	}

	@Test
	fun unboundRotationHandleEditUpdatesOriginAngleScaleAndKeepScaleWithCanvasEditsParity() = runBlocking<Unit> {
		val assetId = AssetId("rot_asset")
		val raster = gradientRaster(32, 32)
		val pool = AssetPool(
			assets = listOf(ImageAsset(assetId, "RotAsset", null, AssetKind.BITMAP, AssetOrigin.USER_IMPORT, DirectRasterPixelData(raster))),
		)
		val layer = SceneLayerRecord(id = LayerId("rot_layer"), assetId = assetId, name = "RotLayer", order = 0, bounds = LayerBounds(16, 16, 32, 32))
		val rot = RotationDeformerNode(
			id = "rot_1",
			name = "Rot1",
			originX = 32f,
			originY = 32f,
			angle = 10f,
			scale = 1.0f,
			baseAngle = 15f,
		)
		val mesh = ArtMeshNode(
			id = "m_rot",
			name = "MeshUnderRot",
			assetId = assetId,
			layerId = "rot_layer",
			restPositions = floatArrayOf(-16f, -16f, 16f, -16f, 16f, 16f, -16f, 16f),
			assetUvs = floatArrayOf(0f, 0f, 32f, 0f, 32f, 32f, 0f, 32f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
			parentDeformerId = "rot_1",
		)
		val rotEntry = SceneKeyformEntry(
			targetKind = SceneKeyformTargetKind.ROTATION,
			targetId = "rot_1",
			coordinate = emptyMap(),
			originX = 32f,
			originY = 32f,
			angle = 10f,
			scale = 1.0f,
		)
		val scene = SceneState(
			canvasWidth = 128,
			canvasHeight = 128,
			deformers = listOf(rot),
			meshes = listOf(mesh),
			keyforms = listOf(rotEntry),
			layers = listOf(layer),
		)
		val doc0 = directSceneDoc(scene, pool, listOf(layer))
		val builder = WorkspacePreviewBuilder()
		val model0 = builder.build(doc0)

		// Drag origin to (44, 52), rotate total angle to 60 deg (angle = 45 deg since baseAngle = 15), scale = 1.5 (handle length 150).
		val totalRad1 = 60.0 * PI / 180.0
		val pts1 = floatArrayOf(
			44f,
			52f,
			44f + (cos(totalRad1) * 150.0).toFloat(),
			52f + (sin(totalRad1) * 150.0).toFloat(),
		)
		val cmd1 = canvasGeomCmd("rotation", "rot_1", pts1)

		val expectedPuppet1 = CanvasEdits.apply(model0.authored.rig.puppet, cmd1)
		val doc1 = WorkspaceDocumentEdits.journal(doc0, model0, buildJsonArray { add(cmd1) })
		val model1 = builder.build(doc1, model0)

		val actualNode1 = doc1.scene.requireDeformer("rot_1") as RotationDeformerNode
		val expectedForm1 = (expectedPuppet1.deformers.single { it.id.raw == "rot_1" } as Deformer.Rotation).geometryGrid!!.cells.single().form
		assertEquals(expectedForm1.originX, actualNode1.originX, 1e-4f, "Origin X must match CanvasEdits")
		assertEquals(expectedForm1.originY, actualNode1.originY, 1e-4f, "Origin Y must match CanvasEdits")
		assertEquals(expectedForm1.angle, actualNode1.angle, 1e-3f, "Angle must match CanvasEdits (not silently dropped)")
		assertEquals(expectedForm1.scale, actualNode1.scale, 1e-4f, "Scale must match CanvasEdits (not silently dropped)")
		assertEquals(45f, actualNode1.angle, 1e-3f)
		assertEquals(1.5f, actualNode1.scale, 1e-4f)

		// Verify evaluated world positions match CanvasEdits AND survive save/reload.
		val eval = RigDeformationEvaluator()
		val expectedWorld1 = eval.evaluate(expectedPuppet1, emptyMap()).worldPositions[DrawableId("m_rot")]!!
		val actualWorld1 = eval.evaluate(model1.rig.puppet, emptyMap()).worldPositions[DrawableId("m_rot")]!!
		for (i in expectedWorld1.indices) {
			assertEquals(expectedWorld1[i], actualWorld1[i], 1e-3f, "Evaluated world coordinate $i drifted after rotation edit")
		}

		// Second edit with keep_scale = true: handle length changes to 250, angle moves by +30 deg, scale MUST remain 1.5!
		val totalRad2 = 90.0 * PI / 180.0
		val pts2 = floatArrayOf(
			50f,
			60f,
			50f + (cos(totalRad2) * 250.0).toFloat(),
			60f + (sin(totalRad2) * 250.0).toFloat(),
		)
		val cmd2 = canvasGeomCmd("rotation", "rot_1", pts2, keepScale = true)
		val expectedPuppet2 = CanvasEdits.apply(model1.authored.rig.puppet, cmd2)
		val doc2 = WorkspaceDocumentEdits.journal(doc1, model1, buildJsonArray { add(cmd2) })
		val actualNode2 = doc2.scene.requireDeformer("rot_1") as RotationDeformerNode
		val expectedForm2 = (expectedPuppet2.deformers.single { it.id.raw == "rot_1" } as Deformer.Rotation).geometryGrid!!.cells.single().form
		assertEquals(expectedForm2.originX, actualNode2.originX, 1e-4f)
		assertEquals(expectedForm2.originY, actualNode2.originY, 1e-4f)
		assertEquals(expectedForm2.angle, actualNode2.angle, 1e-3f)
		assertEquals(expectedForm2.scale, actualNode2.scale, 1e-4f, "keep_scale=true must preserve existing scale 1.5")
		assertEquals(1.5f, actualNode2.scale, 1e-4f)

		// Round-trip save/reload & re-evaluate.
		val reopened = roundTripSaveAndReload(doc2, "rotation-parity")
		val reopenedNode = reopened.scene.requireDeformer("rot_1") as RotationDeformerNode
		assertEquals(actualNode2.originX, reopenedNode.originX, 1e-4f)
		assertEquals(actualNode2.originY, reopenedNode.originY, 1e-4f)
		assertEquals(actualNode2.angle, reopenedNode.angle, 1e-3f)
		assertEquals(actualNode2.scale, reopenedNode.scale, 1e-4f)
		val reopenedModel = builder.build(reopened)
		val expectedWorld2 = eval.evaluate(expectedPuppet2, emptyMap()).worldPositions[DrawableId("m_rot")]!!
		val reopenedWorld2 = eval.evaluate(reopenedModel.rig.puppet, emptyMap()).worldPositions[DrawableId("m_rot")]!!
		for (i in expectedWorld2.indices) {
			assertEquals(expectedWorld2[i], reopenedWorld2[i], 1e-3f, "Round-trip world coordinate $i drifted")
		}
	}

	@Test
	fun meshRestEditPreserveImageTrueVsFalseOnUnboundAndBoundMeshesWithRenderVerification() = runBlocking<Unit> {
		val assetId = AssetId("grad_asset")
		val raster = gradientRaster(64, 64)
		val pool = AssetPool(
			assets = listOf(ImageAsset(assetId, "GradAsset", null, AssetKind.BITMAP, AssetOrigin.USER_IMPORT, DirectRasterPixelData(raster))),
		)
		val layer = SceneLayerRecord(id = LayerId("grad_layer"), assetId = assetId, name = "GradLayer", order = 0, bounds = LayerBounds(16, 16, 64, 64))
		// Unbound mesh covering [16..80, 16..80] in canvas space -> [0..64, 0..64] in asset UV space.
		val unboundMesh = ArtMeshNode(
			id = "m_unbound",
			name = "UnboundMesh",
			assetId = assetId,
			layerId = "grad_layer",
			restPositions = floatArrayOf(16f, 16f, 80f, 16f, 80f, 80f, 16f, 80f),
			assetUvs = floatArrayOf(0f, 0f, 64f, 0f, 64f, 64f, 0f, 64f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		// Bound mesh (has keyform on ParamX -> exercises fallback `remaining` + `preservedMeshes` path!).
		val boundMesh = ArtMeshNode(
			id = "m_bound",
			name = "BoundMesh",
			assetId = assetId,
			layerId = "grad_layer",
			restPositions = floatArrayOf(16f, 16f, 80f, 16f, 80f, 80f, 16f, 80f),
			assetUvs = floatArrayOf(0f, 0f, 64f, 0f, 64f, 64f, 0f, 64f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val param = SceneParameterNode("ParamX", "ParamX", -1f, 1f, 0f)
		val boundKf0 = SceneKeyformEntry(
			targetKind = SceneKeyformTargetKind.MESH,
			targetId = "m_bound",
			coordinate = mapOf("ParamX" to 0f),
			vertexDeltas = FloatArray(8),
		)
		val boundKf1 = SceneKeyformEntry(
			targetKind = SceneKeyformTargetKind.MESH,
			targetId = "m_bound",
			coordinate = mapOf("ParamX" to 1f),
			vertexDeltas = floatArrayOf(4f, 0f, 4f, 0f, 4f, 0f, 4f, 0f),
		)

		val builder = WorkspacePreviewBuilder()
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
		fun renderDoc(doc: WorkspaceDocument): IntArray {
			val (_, atlasOut) = pipeline.buildPreviewFromScene(doc.assets, doc.scene, doc.atlas, doc.rigEdits, doc.config())
			val ir = RigIrCompiler.compileScene(doc.assets, doc.scene, atlasOut, doc.rigEdits, doc.config())
			return IrFrameRenderer.open(ir, false).use {
				it.render(emptyMap(), 0f, FrameSpec(0f, 0f, 96f, 96f, 96, 96)).argb
			}
		}

		// --- Case A: Unbound mesh (fast-path) ---
		val unboundScene = SceneState(canvasWidth = 96, canvasHeight = 96, meshes = listOf(unboundMesh), layers = listOf(layer))
		val docU0 = directSceneDoc(unboundScene, pool, listOf(layer))
		val modelU0 = builder.build(docU0)
		val frameU0 = renderDoc(docU0)

		// Move top-left corner inward by (+10, +8): [26, 24, 80, 16, 80, 80, 16, 80].
		val draggedPts = floatArrayOf(26f, 24f, 80f, 16f, 80f, 80f, 16f, 80f)

		// A1: preserve_image = true -> assetUv[0] MUST shift from (0, 0) to (10, 8) and interior pixels stay identical!
		val cmdPreserve = canvasGeomCmd("mesh", "m_unbound", draggedPts, preserveImage = true)
		val docUPreserve = WorkspaceDocumentEdits.journal(docU0, modelU0, buildJsonArray { add(cmdPreserve) })
		val meshUPreserve = docUPreserve.scene.requireMesh("m_unbound")
		assertContentEquals(draggedPts, meshUPreserve.restPositions)
		assertEquals(10f, meshUPreserve.assetUvs[0], 1e-3f, "preserve_image=true must recompute moved vertex U")
		assertEquals(8f, meshUPreserve.assetUvs[1], 1e-3f, "preserve_image=true must recompute moved vertex V")
		assertEquals(64f, meshUPreserve.assetUvs[2], 1e-3f, "Unmoved vertex U must stay unchanged")
		assertEquals(0f, meshUPreserve.assetUvs[3], 1e-3f, "Unmoved vertex V must stay unchanged")

		// Verify rendered pixel inside the surviving interior (x=48, y=48) is identical when preserve_image=true!
		val frameUPreserve = renderDoc(docUPreserve)
		val pxIdx = 48 * 96 + 48
		assertEquals(frameU0[pxIdx], frameUPreserve[pxIdx], "preserve_image=true must preserve interior rendered texel")

		// A2: preserve_image = false -> assetUvs MUST remain bit-exact (0, 0, ...) while texture stretches/shifts!
		val cmdStretch = canvasGeomCmd("mesh", "m_unbound", draggedPts, preserveImage = false)
		val docUStretch = WorkspaceDocumentEdits.journal(docU0, modelU0, buildJsonArray { add(cmdStretch) })
		val meshUStretch = docUStretch.scene.requireMesh("m_unbound")
		assertContentEquals(draggedPts, meshUStretch.restPositions)
		assertContentEquals(unboundMesh.assetUvs, meshUStretch.assetUvs, "preserve_image=false must keep assetUvs bit-exact")
		val frameUStretch = renderDoc(docUStretch)
		assertFalse(frameU0[pxIdx] == frameUStretch[pxIdx], "preserve_image=false must stretch/shift texture at interior pixel")

		// --- Case B: Bound mesh (fallback `remaining` + `preservedMeshes` path) ---
		val boundScene = SceneState(
			canvasWidth = 96,
			canvasHeight = 96,
			meshes = listOf(boundMesh),
			parameters = listOf(param),
			keyforms = listOf(boundKf0, boundKf1),
			layers = listOf(layer),
		)
		val docB0 = directSceneDoc(boundScene, pool, listOf(layer))
		val modelB0 = builder.build(docB0)

		// B1: preserve_image = true on bound mesh -> preservedMeshes MUST NOT overwrite recomputed assetUvs!
		val cmdBoundPreserve = canvasGeomCmd("mesh", "m_bound", draggedPts, preserveImage = true)
		val docBPreserve = WorkspaceDocumentEdits.journal(docB0, modelB0, buildJsonArray { add(cmdBoundPreserve) })
		val meshBPreserve = docBPreserve.scene.requireMesh("m_bound")
		assertContentEquals(draggedPts, meshBPreserve.restPositions)
		assertEquals(10f, meshBPreserve.assetUvs[0], 1e-3f, "Bound mesh preserve_image=true must keep recomputed U through preservedMeshes")
		assertEquals(8f, meshBPreserve.assetUvs[1], 1e-3f, "Bound mesh preserve_image=true must keep recomputed V through preservedMeshes")
		val frameBPreserve = renderDoc(docBPreserve)
		assertEquals(frameU0[pxIdx], frameBPreserve[pxIdx], "Bound mesh preserve_image=true must preserve interior rendered texel")

		// B2: preserve_image = false on bound mesh -> preservedMeshes MUST preserve om.assetUvs bit-exact!
		val cmdBoundStretch = canvasGeomCmd("mesh", "m_bound", draggedPts, preserveImage = false)
		val docBStretch = WorkspaceDocumentEdits.journal(docB0, modelB0, buildJsonArray { add(cmdBoundStretch) })
		val meshBStretch = docBStretch.scene.requireMesh("m_bound")
		assertContentEquals(draggedPts, meshBStretch.restPositions)
		assertContentEquals(boundMesh.assetUvs, meshBStretch.assetUvs, "Bound mesh preserve_image=false must keep assetUvs bit-exact")

		// Round-trip save/reload on preserve_image=true edited document!
		val reopened = roundTripSaveAndReload(docBPreserve, "mesh-preserve-image")
		val reopenedMesh = reopened.scene.requireMesh("m_bound")
		assertContentEquals(meshBPreserve.restPositions, reopenedMesh.restPositions)
		for (i in meshBPreserve.assetUvs.indices) {
			assertEquals(meshBPreserve.assetUvs[i], reopenedMesh.assetUvs[i], 1e-3f, "Saved/reloaded assetUvs[$i] drifted")
		}
		assertEquals(frameU0[pxIdx], renderDoc(reopened)[pxIdx], "Reopened preserve_image=true render must match")
	}

	@Test
	fun boundWarpRestDragShiftsAllKeyformsAndBlendShapesAndHonorsPreserveImage() = runBlocking<Unit> {
		val assetId = AssetId("warp_asset")
		val raster = gradientRaster(32, 32)
		val pool = AssetPool(
			assets = listOf(ImageAsset(assetId, "WarpAsset", null, AssetKind.BITMAP, AssetOrigin.USER_IMPORT, DirectRasterPixelData(raster))),
		)
		val layer = SceneLayerRecord(id = LayerId("warp_layer"), assetId = assetId, name = "WarpLayer", order = 0, bounds = LayerBounds(20, 20, 32, 32))

		// 1x1 warp covering [0..100, 0..100] at rest (ParamX = 0), shifted -15 at ParamX = -30 and +20 at ParamX = +30.
		val cpRest = floatArrayOf(0f, 0f, 100f, 0f, 0f, 100f, 100f, 100f)
		val cpNeg = floatArrayOf(-15f, 0f, 85f, 0f, -15f, 100f, 85f, 100f)
		val cpPos = floatArrayOf(20f, 5f, 120f, 5f, 20f, 105f, 120f, 105f)

		val warp = WarpDeformerNode(
			id = "w_bound",
			name = "BoundWarp",
			rows = 1,
			columns = 1,
			controlPoints = cpRest.copyOf(),
			isQuadTransform = true,
		)
		val childMesh = ArtMeshNode(
			id = "m_child",
			name = "ChildMesh",
			assetId = assetId,
			layerId = "warp_layer",
			// Parent-local coordinates inside [0..1, 0..1] of w_bound (canvas [20..52, 20..52]).
			restPositions = floatArrayOf(0.2f, 0.2f, 0.52f, 0.2f, 0.52f, 0.52f, 0.2f, 0.52f),
			assetUvs = floatArrayOf(0f, 0f, 32f, 0f, 32f, 32f, 0f, 32f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
			parentDeformerId = "w_bound",
		)
		val childRot = RotationDeformerNode(
			id = "r_child",
			name = "ChildRot",
			parentDeformerId = "w_bound",
			originX = 0.5f,
			originY = 0.5f,
			angle = 0f,
			scale = 1f,
		)
		val paramX = SceneParameterNode("ParamAngleX", "Angle X", -30f, 30f, 0f, kind = ParameterKind.NORMAL.name)
		val paramBS = SceneParameterNode("ParamBS", "Warp BS", 0f, 1f, 0f, kind = ParameterKind.BLEND_SHAPE.name)
		val sceneNoBs = SceneState(
			canvasWidth = 256,
			canvasHeight = 256,
			deformers = listOf(warp, childRot),
			meshes = listOf(childMesh),
			parameters = listOf(paramX, paramBS),
			keyforms = listOf(
				SceneKeyformEntry(SceneKeyformTargetKind.WARP, "w_bound", mapOf("ParamAngleX" to -30f), controlPoints = cpNeg.copyOf()),
				SceneKeyformEntry(SceneKeyformTargetKind.WARP, "w_bound", mapOf("ParamAngleX" to 0f), controlPoints = cpRest.copyOf()),
				SceneKeyformEntry(SceneKeyformTargetKind.WARP, "w_bound", mapOf("ParamAngleX" to 30f), controlPoints = cpPos.copyOf()),
				SceneKeyformEntry(SceneKeyformTargetKind.ROTATION, "r_child", emptyMap(), originX = 0.5f, originY = 0.5f, angle = 0f, scale = 1f),
			),
			layers = listOf(layer),
		)

		val builder = WorkspacePreviewBuilder()
		val eval = RigDeformationEvaluator()

		// --- Case A: Bound warp rest drag (no blendShapes, preserve_image = false) shifts ALL bound keyforms ---
		val docA0 = directSceneDoc(sceneNoBs, pool, listOf(layer))
		val modelA0 = builder.build(docA0)
		// Shift rest lattice by (+12, -8).
		val shiftedRest = FloatArray(cpRest.size) { i -> cpRest[i] + if (i % 2 == 0) 12f else -8f }
		val cmdShift = canvasGeomCmd("warp", "w_bound", shiftedRest, preserveImage = false, preserveChildren = false)

		val expectedPuppetA = CanvasEdits.apply(modelA0.authored.rig.puppet, cmdShift)
		val docA1 = WorkspaceDocumentEdits.journal(docA0, modelA0, buildJsonArray { add(cmdShift) })
		val modelA1 = builder.build(docA1, modelA0)

		for (xVal in listOf(-30f, 0f, 30f)) {
			val pose = mapOf(ParameterId("ParamAngleX") to xVal)
			val expPos = eval.evaluate(expectedPuppetA, pose).worldPositions[DrawableId("m_child")]!!
			val actPos = eval.evaluate(modelA1.rig.puppet, pose).worldPositions[DrawableId("m_child")]!!
			for (i in expPos.indices) {
				assertEquals(expPos[i], actPos[i], 1e-3f, "Bound warp keyform at ParamAngleX=$xVal must shift by (+12, -8)")
			}
		}

		// --- Case B: Bound warp WITH blendShapes shifts BOTH all bound keyforms AND blendShape forms ---
		val baseRig = SceneStateMapper.toBuiltRig(sceneNoBs, docA0.atlas.plan, assets = pool)
		val bsCp = FloatArray(cpRest.size) { i -> cpRest[i] + if (i % 2 == 0) 0f else 18f }
		val puppetWithBs = baseRig.puppet.copy(
			deformers = baseRig.puppet.deformers.map { d ->
				if (d.id.raw == "w_bound" && d is Deformer.Warp) {
					d.copy(
						blendShapes = listOf(
							BlendShapeBinding(
								parameterId = ParameterId("ParamBS"),
								keys = floatArrayOf(0f, 1f),
								neutralIndex = 0,
								forms = listOf(null, WarpForm(bsCp)),
							),
						),
					)
				} else d
			},
		)
		val sceneWithBs = SceneStateMapper.fromRig(
			rig = baseRig.copy(puppet = puppetWithBs),
			source = docA0.source,
			assets = pool,
			atlas = modelA0.atlas,
			plan = docA0.atlas.plan,
		)
		val docB0 = docA0.withScene(sceneWithBs)
		val modelB0 = builder.build(docB0)

		val expectedPuppetB = CanvasEdits.apply(modelB0.authored.rig.puppet, cmdShift)
		val docB1 = WorkspaceDocumentEdits.journal(docB0, modelB0, buildJsonArray { add(cmdShift) })
		val modelB1 = builder.build(docB1, modelB0)

		// Verify blendShape controlPoints shifted by (+12, -8) AND evaluation at ParamBS=1, ParamAngleX=30 matches CanvasEdits!
		val actualWarpBs = (modelB1.authored.rig.puppet.deformers.single { it.id.raw == "w_bound" } as Deformer.Warp)
			.blendShapes.single().forms[1]!!
		val expectedWarpBs = (expectedPuppetB.deformers.single { it.id.raw == "w_bound" } as Deformer.Warp)
			.blendShapes.single().forms[1]!!
		for (i in expectedWarpBs.controlPoints.indices) {
			assertEquals(expectedWarpBs.controlPoints[i], actualWarpBs.controlPoints[i], 1e-3f, "Warp blendShape controlPoints[$i] must shift")
		}
		val bsPose = mapOf(ParameterId("ParamAngleX") to 30f, ParameterId("ParamBS") to 1f)
		val expBsWorld = eval.evaluate(expectedPuppetB, bsPose).worldPositions[DrawableId("m_child")]!!
		val actBsWorld = eval.evaluate(modelB1.rig.puppet, bsPose).worldPositions[DrawableId("m_child")]!!
		for (i in expBsWorld.indices) {
			assertEquals(expBsWorld[i], actBsWorld[i], 1e-3f, "Evaluated world position with active blendShape drifted at $i")
		}

		// --- Case C: Bound warp rest drag with preserve_image = true (and preserve_children omitted) remaps children ---
		val worldBeforeC = eval.evaluate(modelB0.rig.puppet, emptyMap()).worldPositions[DrawableId("m_child")]!!
		val expandedRest = floatArrayOf(-10f, -10f, 120f, -10f, -10f, 110f, 120f, 110f)
		val cmdPreserveImage = canvasGeomCmd("warp", "w_bound", expandedRest, preserveImage = true)

		val expectedPuppetC = CanvasEdits.apply(modelB0.authored.rig.puppet, cmdPreserveImage)
		val docC1 = WorkspaceDocumentEdits.journal(docB0, modelB0, buildJsonArray { add(cmdPreserveImage) })
		val modelC1 = builder.build(docC1, modelB0)

		// Child mesh world positions MUST stay invariant (same as before warp resize) AND assetUvs stay bit-exact!
		val worldAfterC = eval.evaluate(modelC1.rig.puppet, emptyMap()).worldPositions[DrawableId("m_child")]!!
		for (i in worldBeforeC.indices) {
			assertEquals(worldBeforeC[i], worldAfterC[i], 1e-2f, "preserve_image=true on warp must keep child mesh world pos $i fixed")
		}
		val expectedChildC = eval.evaluate(expectedPuppetC, emptyMap()).worldPositions[DrawableId("m_child")]!!
		for (i in expectedChildC.indices) {
			assertEquals(expectedChildC[i], worldAfterC[i], 1e-3f, "preserve_image=true on warp must match CanvasEdits")
		}
		assertContentEquals(
			childMesh.assetUvs,
			docC1.scene.requireMesh("m_child").assetUvs,
			"preserve_image=true warp child remap must keep child assetUvs bit-exact",
		)
		// Child rotation pivot should have been remapped too (no longer 0.5, 0.5 in the expanded lattice).
		val remappedRot = docC1.scene.requireDeformer("r_child") as RotationDeformerNode
		val expectedRemappedRot = (expectedPuppetC.deformers.single { it.id.raw == "r_child" } as Deformer.Rotation)
			.geometryGrid!!.cells.single().form
		assertEquals(expectedRemappedRot.originX, remappedRot.originX, 1e-3f)
		assertEquals(expectedRemappedRot.originY, remappedRot.originY, 1e-3f)
		assertTrue(abs(remappedRot.originX - 0.5f) > 1e-2f, "Child rotation pivot must be remapped into resized warp")

		// Round-trip save/reload on Case B (blendShapes + bound keyforms) AND Case C (preserve_image child remap)!
		val reopenedB = roundTripSaveAndReload(docB1, "warp-bound-bs")
		val reopenedModelB = builder.build(reopenedB)
		val reopenedBsWorld = eval.evaluate(reopenedModelB.rig.puppet, bsPose).worldPositions[DrawableId("m_child")]!!
		for (i in expBsWorld.indices) {
			assertEquals(expBsWorld[i], reopenedBsWorld[i], 1e-3f, "Reopened warp+blendShape world pos $i drifted")
		}

		val reopenedC = roundTripSaveAndReload(docC1, "warp-preserve-image")
		val reopenedModelC = builder.build(reopenedC)
		val reopenedWorldC = eval.evaluate(reopenedModelC.rig.puppet, emptyMap()).worldPositions[DrawableId("m_child")]!!
		for (i in worldBeforeC.indices) {
			assertEquals(worldBeforeC[i], reopenedWorldC[i], 1e-2f, "Reopened warp preserve_image world pos $i drifted")
		}
	}
}
