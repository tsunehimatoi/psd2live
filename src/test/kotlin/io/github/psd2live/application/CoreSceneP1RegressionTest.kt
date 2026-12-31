package io.github.psd2live.application

import io.github.psd2live.application.clipboard.ClipboardSelection
import io.github.psd2live.application.clipboard.UnifiedClipboardEngine
import io.github.psd2live.application.scene.DeformerDeleteMode
import io.github.psd2live.application.scene.SceneDeleteMutation
import io.github.psd2live.application.scene.SceneDeleteTarget
import io.github.psd2live.core.RigGeometryTools
import io.github.psd2live.core.applyKeyformDelete
import io.github.psd2live.core.scene.SceneBezierEdits
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigKeyformDeleteEdit
import io.github.psd2live.document.RigTargetKind
import io.github.psd2live.document.RigTargetRef
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetFolder
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.asset.SceneLayerRecord
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.PartNode
import io.github.psd2live.document.scene.RotationDeformerNode
import io.github.psd2live.document.scene.SceneChildRef
import io.github.psd2live.document.scene.SceneDeformPathNode
import io.github.psd2live.document.scene.SceneDeformPathPoint
import io.github.psd2live.document.scene.SceneGlueNode
import io.github.psd2live.document.scene.SceneGluePair
import io.github.psd2live.document.scene.SceneKeyformEntry
import io.github.psd2live.document.scene.SceneKeyformTargetKind
import io.github.psd2live.document.scene.SceneParameterNode
import io.github.psd2live.document.scene.SceneReferenceNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.SceneVertexGroupNode
import io.github.psd2live.document.scene.WarpDeformerNode
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceLayout
import io.github.psd2live.rig.edit.withParameterDeleted
import io.github.psd2live.rig.model.AlphaBlendMode
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.BlendShapeBinding
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.DeformInfluence
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.InfluenceBlendMode
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshForm
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.Part
import io.github.psd2live.rig.model.PartComposite
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.SurfaceSlice
import io.github.psd2live.rig.model.WarpLatticeForm
import io.github.psd2live.rig.model.withDerivedRenderRoot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Focused regression tests for Core Scene / Delete / Bezier / Clipboard / Extensions P1 batch:
 * P1-5, P1-6, P1-11, P1-12, P1-13, P1-14.
 */
class CoreSceneP1RegressionTest {
	private fun raster(w: Int, h: Int, r: Int, g: Int, b: Int, a: Int = 255): LayerRaster {
		val rgba = ByteArray(w * h * 4)
		for (i in 0 until w * h) {
			rgba[i * 4] = r.toByte()
			rgba[i * 4 + 1] = g.toByte()
			rgba[i * 4 + 2] = b.toByte()
			rgba[i * 4 + 3] = a.toByte()
		}
		return LayerRaster(w, h, rgba)
	}

	private fun quadMesh(
		id: String,
		assetId: AssetId,
		layerId: String?,
		parentDeformerId: String? = null,
		partId: String? = null,
		maskedBy: List<String> = emptyList(),
	): ArtMeshNode = ArtMeshNode(
		id = id,
		name = id,
		assetId = assetId,
		layerId = layerId,
		restPositions = floatArrayOf(0f, 0f, 16f, 0f, 16f, 16f, 0f, 16f),
		assetUvs = floatArrayOf(0f, 0f, 16f, 0f, 16f, 16f, 0f, 16f),
		indices = intArrayOf(0, 1, 2, 0, 2, 3),
		parentDeformerId = parentDeformerId,
		partId = partId,
		maskedBy = maskedBy,
	)

	private fun rectLattice(rows: Int, cols: Int, x0: Float, y0: Float, x1: Float, y1: Float): FloatArray {
		val out = FloatArray((rows + 1) * (cols + 1) * 2)
		for (r in 0..rows) for (c in 0..cols) {
			val i = (r * (cols + 1) + c) * 2
			out[i] = x0 + (x1 - x0) * c / cols
			out[i + 1] = y0 + (y1 - y0) * r / rows
		}
		return out
	}

	private fun baseFixture(): Pair<WorkspaceDocument, SceneState> {
		val folder = AssetFolder("folder_head", "Head", parentId = null)
		val faceAsset = ImageAsset(AssetId("asset_face"), "Face", folder.id, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(raster(16, 16, 240, 200, 180)))
		val eyeAsset = ImageAsset(AssetId("asset_eye"), "Eye", folder.id, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(raster(16, 16, 40, 90, 220)))
		val refAsset = ImageAsset(AssetId("asset_ref"), "Ref", folder.id, AssetKind.BITMAP, AssetOrigin.USER_IMPORT, DirectRasterPixelData(raster(16, 16, 120, 120, 120)))
		val pool = AssetPool(listOf(folder), listOf(faceAsset, eyeAsset, refAsset))

		val recFace = SceneLayerRecord(LayerId("layer_face"), faceAsset.id, "Face", order = 1, bounds = LayerBounds(0, 0, 16, 16))
		val recEye = SceneLayerRecord(LayerId("layer_eye"), eyeAsset.id, "Eye", order = 0, bounds = LayerBounds(2, 2, 16, 16))
		val source = AssetBackedSourceArt(64, 64, pool, listOf(recFace, recEye))
		val ref = SceneReferenceNode(id = "ref_1", assetId = refAsset.id, rect = LayerCanvasRect(0f, 0f, 32f, 32f))
		val doc = WorkspaceDocument(
			source = source,
			layerVisibility = mapOf("layer_face" to true, "layer_eye" to true),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty,
			layout = WorkspaceLayout.Empty,
			assets = pool,
		)

		val partHead = PartNode("part_head", "Head", null, listOf(SceneChildRef.MeshRef("mesh_face"), SceneChildRef.MeshRef("mesh_eye")))
		val rotHead = RotationDeformerNode("rot_head", "HeadRot", parentDeformerId = null, partId = "part_head", originX = 32f, originY = 32f)
		val warpEye = WarpDeformerNode(
			"warp_eye",
			"EyeWarp",
			parentDeformerId = "rot_head",
			partId = "part_head",
			rows = 2,
			columns = 2,
			controlPoints = rectLattice(2, 2, 0f, 0f, 16f, 16f),
		)
		val meshFace = quadMesh("mesh_face", faceAsset.id, "layer_face", parentDeformerId = "rot_head", partId = "part_head")
		val meshEye = quadMesh("mesh_eye", eyeAsset.id, "layer_eye", parentDeformerId = "warp_eye", partId = "part_head", maskedBy = listOf("mesh_face"))
		val paramX = SceneParameterNode("ParamAngleX", "Angle X", -30f, 30f, 0f)
		val kfEye = SceneKeyformEntry(SceneKeyformTargetKind.MESH, "mesh_eye", mapOf("ParamAngleX" to 30f), vertexDeltas = floatArrayOf(3f, 0f, 3f, 0f, 3f, 0f, 3f, 0f))
		val glue = SceneGlueNode("glue_fe", "mesh_face", "mesh_eye", listOf(SceneGluePair(0, 0, 0.5f, 0.5f)))
		val path = SceneDeformPathNode("path_eye", "mesh_eye", listOf(SceneDeformPathPoint(0, 1, 2, 1f, 0f, 0f), SceneDeformPathPoint(0, 1, 2, 0f, 1f, 0f)))
		val vg = SceneVertexGroupNode("pin_eye", "mesh_eye", "pin", floatArrayOf(1f, 0f, 0f, 1f))
		val scene = SceneState(
			canvasWidth = 64,
			canvasHeight = 64,
			parts = listOf(partHead),
			deformers = listOf(rotHead, warpEye),
			meshes = listOf(meshFace, meshEye),
			rootChildren = listOf(SceneChildRef.PartRef("part_head")),
			parameters = listOf(paramX),
			keyforms = listOf(kfEye),
			glues = listOf(glue),
			deformPaths = listOf(path),
			vertexGroups = listOf(vg),
			references = listOf(ref),
		)
		return doc.withScene(scene) to scene
	}

	@Test
	fun p1_5_bezierControlsPreservedOnParameterDeleteSingleKeyCollapseAndEpsKeyLookup() {
		val paramId = ParameterId("ParamShift")
		val ptsNeg = rectLattice(4, 4, 10f, 10f, 110f, 110f)
		val ptsZero = rectLattice(4, 4, 20f, 20f, 120f, 120f)
		val ptsPos = rectLattice(4, 4, 30f, 30f, 130f, 130f)
		val warp = Deformer.Warp(
			id = DeformerId("WarpA"),
			name = "WarpA",
			parent = null,
			partId = null,
			rows = 4,
			columns = 4,
			isQuadTransform = true,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(paramId, floatArrayOf(-1f, 0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), WarpLatticeForm(ptsNeg)),
					KeyformCell(intArrayOf(1), WarpLatticeForm(ptsZero)),
					KeyformCell(intArrayOf(2), WarpLatticeForm(ptsPos)),
				),
			),
		)
		var model = PuppetModel(
			parameters = listOf(Parameter(paramId, "Shift", -1f, 1f, 0f)),
			parts = emptyList(),
			deformers = listOf(warp),
			drawables = emptyList(),
			rootChildren = emptyList(),
			rootPartId = null,
			canvasWidth = 200f,
			canvasHeight = 200f,
		).withDerivedRenderRoot()

		// Save custom 3x3 Bezier controls at ParamShift = 0f.
		model = SceneBezierEdits.apply(
			model,
			SceneBezierEdits.prepare(
				model,
				"divisions",
				buildJsonObject {
					put("target", "warp:WarpA")
					putJsonObject("coordinate") { put("ParamShift", 0f) }
					put("rows", 3)
					put("columns", 3)
				},
			),
		)
		model = SceneBezierEdits.apply(
			model,
			SceneBezierEdits.prepare(
				model,
				"handle",
				buildJsonObject {
					put("target", "warp:WarpA")
					putJsonObject("coordinate") { put("ParamShift", 0f) }
					put("row", 1)
					put("column", 1)
					put("direction", "right")
					put("x", 65f)
					put("y", 52f)
					put("smooth", true)
				},
			),
		)
		val beforeControls = SceneBezierEdits.read(model, "WarpA", mapOf("ParamShift" to 0f))
		assertTrue(beforeControls.persisted, "Edited Bezier controls must be persisted")

		// 1. EPS_KEY tolerance + -0.0f normalization in SceneBezierEdits.read().
		val negZeroControls = SceneBezierEdits.read(model, "WarpA", mapOf("ParamShift" to -0.0f))
		assertTrue(negZeroControls.persisted, "-0.0f lookup must match 0.0f persisted Bezier controls")
		assertEquals(beforeControls.state.handles, negZeroControls.state.handles)

		val jitteredControls = SceneBezierEdits.read(model, "WarpA", mapOf("ParamShift" to 0.0004f))
		assertTrue(jitteredControls.persisted, "Coordinate within EPS_KEY must match persisted Bezier controls")
		assertEquals(beforeControls.state.handles, jitteredControls.state.handles)

		// 2. PuppetModel.withParameterDeleted preserves Bezier controls remapped to 0-axis key "".
		val afterParamDelete = model.withParameterDeleted(paramId)
		val afterParamControls = SceneBezierEdits.read(afterParamDelete, "WarpA", emptyMap())
		assertTrue(afterParamControls.persisted, "withParameterDeleted must preserve persisted Bezier controls")
		assertEquals(3, afterParamControls.state.bezierRows)
		assertEquals(3, afterParamControls.state.bezierCols)
		assertEquals(beforeControls.state.anchors, afterParamControls.state.anchors)
		assertEquals(beforeControls.state.handles, afterParamControls.state.handles)

		// 3. Single-key removal collapsing a 2-key axis preserves surviving key's Bezier controls.
		val afterDropPos = applyKeyformDelete(
			model,
			RigKeyformDeleteEdit(RigTargetRef(RigTargetKind.WARP_DEFORMER, "WarpA"), "ParamShift", keyValue = 1f),
		)
		assertTrue(SceneBezierEdits.read(afterDropPos, "WarpA", mapOf("ParamShift" to 0f)).persisted)
		val afterCollapseToZero = applyKeyformDelete(
			afterDropPos,
			RigKeyformDeleteEdit(RigTargetRef(RigTargetKind.WARP_DEFORMER, "WarpA"), "ParamShift", keyValue = -1f),
		)
		val collapsedControls = SceneBezierEdits.read(afterCollapseToZero, "WarpA", emptyMap())
		assertTrue(collapsedControls.persisted, "Single-key removal collapsing last 2-key axis must preserve Bezier controls")
		assertEquals(beforeControls.state.anchors, collapsedControls.state.anchors)
		assertEquals(beforeControls.state.handles, collapsedControls.state.handles)

		// 4. SceneDeleteMutation.delete(Parameter) also preserves Bezier controls on WarpDeformerNode.
		val (doc, _) = baseFixture()
		val warpAfterEdit = model.deformers.single() as Deformer.Warp
		val editedZeroPoints = RigGeometryTools.geometry(model, "warp", "WarpA", mapOf("ParamShift" to 0f)).points
		val scene = SceneState(
			canvasWidth = 200,
			canvasHeight = 200,
			deformers = listOf(
				WarpDeformerNode(
					id = "WarpA",
					name = "WarpA",
					rows = 4,
					columns = 4,
					controlPoints = editedZeroPoints.copyOf(),
					isQuadTransform = true,
					bezierRows = warpAfterEdit.bezierRows,
					bezierColumns = warpAfterEdit.bezierColumns,
					bezierControlsByKey = warpAfterEdit.bezierControlsByKey,
				),
			),
			parameters = listOf(SceneParameterNode("ParamShift", "Shift", -1f, 1f, 0f)),
			keyforms = listOf(
				SceneKeyformEntry(SceneKeyformTargetKind.WARP, "WarpA", mapOf("ParamShift" to -1f), controlPoints = ptsNeg),
				SceneKeyformEntry(SceneKeyformTargetKind.WARP, "WarpA", mapOf("ParamShift" to 0f), controlPoints = editedZeroPoints),
				SceneKeyformEntry(SceneKeyformTargetKind.WARP, "WarpA", mapOf("ParamShift" to 1f), controlPoints = ptsPos),
			),
		)
		val mutated = SceneDeleteMutation.delete(doc, scene, listOf(SceneDeleteTarget.Parameter("ParamShift")))
		val compiled = SceneStateMapper.toPuppetModel(mutated.scene)
		val sceneControls = SceneBezierEdits.read(compiled, "WarpA", emptyMap())
		assertTrue(sceneControls.persisted, "SceneDeleteMutation Parameter delete must preserve persisted Bezier controls")
		assertEquals(beforeControls.state.handles, sceneControls.state.handles)
	}

	@Test
	fun p1_6_sceneDeleteParameterPreservesZeroAxisGeometryLiftsChannelsAndInterpolatesMultiAxis() {
		val (doc, _) = baseFixture()
		val warp = WarpDeformerNode(
			id = "WarpMid",
			name = "WarpMid",
			rows = 1,
			columns = 1,
			controlPoints = floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f, 10f, 10f),
			isQuadTransform = true,
		)
		val rot = RotationDeformerNode(
			id = "RotLift",
			name = "RotLift",
			originX = 0f,
			originY = 0f,
			angle = 0f,
			scale = 1f,
			opacity = 1f,
			flipX = false,
			flipY = false,
		)
		val meshA = quadMesh("MeshA", AssetId("asset_face"), "layer_face")
		val meshB = quadMesh("MeshB", AssetId("asset_eye"), "layer_eye")
		val glue = SceneGlueNode("GlueAB", "MeshA", "MeshB", listOf(SceneGluePair(0, 0, 0.5f, 0.5f)), intensity = 1f)
		val scene = SceneState(
			canvasWidth = 200,
			canvasHeight = 200,
			deformers = listOf(warp, rot),
			meshes = listOf(meshA, meshB),
			glues = listOf(glue),
			parameters = listOf(
				SceneParameterNode("ParamX", "X", -1f, 1f, 0f),
				SceneParameterNode("ParamY", "Y", 0f, 1f, 0f),
			),
			keyforms = listOf(
				// 1. 2-key [-1, +1] Warp with default 0f -> must interpolate midpoint on delete!
				SceneKeyformEntry(SceneKeyformTargetKind.WARP, "WarpMid", mapOf("ParamX" to -1f), controlPoints = floatArrayOf(0f, 0f, 100f, 0f, 0f, 100f, 100f, 100f)),
				SceneKeyformEntry(SceneKeyformTargetKind.WARP, "WarpMid", mapOf("ParamX" to 1f), controlPoints = floatArrayOf(20f, 40f, 120f, 40f, 20f, 140f, 120f, 140f)),
				// 2. Rotation with geometry + opacity + multiplyColor + flipX/flipY bound to ParamX.
				SceneKeyformEntry(SceneKeyformTargetKind.ROTATION, "RotLift", mapOf("ParamX" to -1f), originX = 10f, originY = 20f, angle = -30f, scale = 1f),
				SceneKeyformEntry(SceneKeyformTargetKind.ROTATION, "RotLift", mapOf("ParamX" to 0f), originX = 50f, originY = 60f, angle = 15f, scale = 1.5f),
				SceneKeyformEntry(SceneKeyformTargetKind.ROTATION, "RotLift", mapOf("ParamX" to 1f), originX = 90f, originY = 100f, angle = 45f, scale = 2f),
				SceneKeyformEntry(SceneKeyformTargetKind.ROTATION, "RotLift", mapOf("ParamX" to -1f), opacity = 0.2f),
				SceneKeyformEntry(SceneKeyformTargetKind.ROTATION, "RotLift", mapOf("ParamX" to 1f), opacity = 0.8f),
				SceneKeyformEntry(SceneKeyformTargetKind.ROTATION, "RotLift", mapOf("ParamX" to 0f), multiplyColor = floatArrayOf(0.4f, 0.6f, 0.8f)),
				SceneKeyformEntry(SceneKeyformTargetKind.ROTATION, "RotLift", mapOf("ParamX" to 0f), flipX = true, flipY = true),
				// 3. Multi-axis MeshA (ParamX in [-1, 1], ParamY in [0, 1]) -> deleting ParamX must interpolate at 0f!
				SceneKeyformEntry(SceneKeyformTargetKind.MESH, "MeshA", mapOf("ParamX" to -1f, "ParamY" to 0f), vertexDeltas = FloatArray(8) { 0f }),
				SceneKeyformEntry(SceneKeyformTargetKind.MESH, "MeshA", mapOf("ParamX" to 1f, "ParamY" to 0f), vertexDeltas = FloatArray(8) { 10f }),
				SceneKeyformEntry(SceneKeyformTargetKind.MESH, "MeshA", mapOf("ParamX" to -1f, "ParamY" to 1f), vertexDeltas = FloatArray(8) { 2f }),
				SceneKeyformEntry(SceneKeyformTargetKind.MESH, "MeshA", mapOf("ParamX" to 1f, "ParamY" to 1f), vertexDeltas = FloatArray(8) { 14f }),
				// MeshA drawOrder & opacity channels on ParamX only -> must lift to MeshA static fields!
				SceneKeyformEntry(SceneKeyformTargetKind.MESH, "MeshA", mapOf("ParamX" to -1f), drawOrder = 400f),
				SceneKeyformEntry(SceneKeyformTargetKind.MESH, "MeshA", mapOf("ParamX" to 1f), drawOrder = 600f),
				SceneKeyformEntry(SceneKeyformTargetKind.MESH, "MeshA", mapOf("ParamX" to -1f), opacity = 0.3f),
				SceneKeyformEntry(SceneKeyformTargetKind.MESH, "MeshA", mapOf("ParamX" to 1f), opacity = 0.9f),
				// Glue intensity on ParamX only -> must lift to GlueAB.intensity!
				SceneKeyformEntry(SceneKeyformTargetKind.GLUE, "GlueAB", mapOf("ParamX" to -1f), glueIntensity = 0.2f),
				SceneKeyformEntry(SceneKeyformTargetKind.GLUE, "GlueAB", mapOf("ParamX" to 1f), glueIntensity = 0.6f),
			),
		)

		val res = SceneDeleteMutation.delete(doc, scene, listOf(SceneDeleteTarget.Parameter("ParamX")))
		val after = res.scene

		// Warp midpoint preserved.
		val afterWarp = after.requireDeformer("WarpMid") as WarpDeformerNode
		assertContentEquals(floatArrayOf(10f, 20f, 110f, 20f, 10f, 120f, 110f, 120f), afterWarp.controlPoints)

		// Rotation geometry & lifted channels preserved.
		val afterRot = after.requireDeformer("RotLift") as RotationDeformerNode
		assertEquals(50f, afterRot.originX, 1e-4f)
		assertEquals(60f, afterRot.originY, 1e-4f)
		assertEquals(15f, afterRot.angle, 1e-4f)
		assertEquals(1.5f, afterRot.scale, 1e-4f)
		assertEquals(0.5f, afterRot.opacity, 1e-4f)
		assertTrue(afterRot.flipX)
		assertTrue(afterRot.flipY)
		val compiledPuppet = SceneStateMapper.toPuppetModel(after)
		val compiledRot = compiledPuppet.deformers.single { it.id.raw == "RotLift" } as Deformer.Rotation
		assertEquals(ColorRgb(0.4f, 0.6f, 0.8f), compiledRot.multiplyColor)

		// Multi-axis MeshA interpolated at ParamX = 0f -> Y=0 gives 5f, Y=1 gives 8f!
		val meshAKfs = after.keyforms.filter { it.targetKind == SceneKeyformTargetKind.MESH && it.targetId == "MeshA" && it.vertexDeltas != null }
		assertEquals(2, meshAKfs.size)
		assertEquals(5f, meshAKfs.single { it.coordinate == mapOf("ParamY" to 0f) }.vertexDeltas!![0], 1e-4f)
		assertEquals(8f, meshAKfs.single { it.coordinate == mapOf("ParamY" to 1f) }.vertexDeltas!![0], 1e-4f)

		// Lifted MeshA static drawOrder & opacity, and GlueAB intensity.
		val afterMeshA = after.requireMesh("MeshA")
		assertEquals(500f, afterMeshA.drawOrder, 1e-4f)
		assertEquals(0.6f, afterMeshA.opacity, 1e-4f)
		assertEquals(0.4f, after.glues.single { it.id == "GlueAB" }.intensity, 1e-4f)
	}

	@Test
	fun p1_11_clipboardCutCapturesDependentsForCanvasLayerAssetAndAssetFolderLosslessly() {
		val (doc, scene) = baseFixture()
		val clip = UnifiedClipboardEngine()

		// 1. Cut + Paste CanvasLayer restores BOTH layer AND owned ArtMesh (with keyforms/paths/vertexGroups)!
		val cutLayer = clip.cut("proj-a", doc, scene, listOf(ClipboardSelection.CanvasLayer("layer_eye")))
		assertTrue(cutLayer.document.source.layers.none { it.id.raw == "layer_eye" })
		assertNull(cutLayer.scene.mesh("mesh_eye"))
		val pastedLayer = clip.paste("proj-a", cutLayer.document, cutLayer.scene)
		assertTrue(pastedLayer.document.source.layers.any { it.id.raw == "layer_eye" })
		assertNotNull(pastedLayer.scene.mesh("mesh_eye"), "Cut+Paste of CanvasLayer must restore owned ArtMesh")
		assertTrue(pastedLayer.scene.keyforms.any { it.targetId == "mesh_eye" })
		assertTrue(pastedLayer.scene.deformPaths.any { it.meshId == "mesh_eye" })
		assertTrue(pastedLayer.scene.vertexGroups.any { it.meshId == "mesh_eye" })

		// 2. Cut + Paste Asset restores asset, dependent layer, AND dependent ArtMesh!
		val cutAsset = clip.cut("proj-a", doc, scene, listOf(ClipboardSelection.Asset(AssetId("asset_eye"))))
		assertNull(cutAsset.document.assets.asset("asset_eye"))
		assertNull(cutAsset.scene.mesh("mesh_eye"))
		assertTrue(cutAsset.document.source.layers.none { it.id.raw == "layer_eye" })
		val pastedAsset = clip.paste("proj-a", cutAsset.document, cutAsset.scene)
		assertNotNull(pastedAsset.document.assets.asset("asset_eye"))
		assertNotNull(pastedAsset.scene.mesh("mesh_eye"), "Cut+Paste of Asset must restore dependent ArtMesh")
		assertTrue(pastedAsset.document.source.layers.any { it.id.raw == "layer_eye" })

		// 3. Cut + Paste AssetFolder restores folder, assets, layers, meshes, internal glues, masks, and references!
		val cutFolder = clip.cut("proj-a", doc, scene, listOf(ClipboardSelection.AssetFolder("folder_head")))
		assertTrue(cutFolder.document.assets.folders.isEmpty())
		assertTrue(cutFolder.scene.meshes.isEmpty())
		assertTrue(cutFolder.scene.references.isEmpty())
		val pastedFolder = clip.paste("proj-a", cutFolder.document, cutFolder.scene)
		assertEquals(1, pastedFolder.document.assets.folders.size)
		assertEquals(3, pastedFolder.document.assets.assets.size)
		assertNotNull(pastedFolder.scene.mesh("mesh_face"))
		assertNotNull(pastedFolder.scene.mesh("mesh_eye"))
		assertEquals(listOf("mesh_face"), pastedFolder.scene.requireMesh("mesh_eye").maskedBy)
		assertTrue(pastedFolder.scene.glues.any { it.meshA == "mesh_face" && it.meshB == "mesh_eye" })
		assertEquals(1, pastedFolder.scene.references.size)
		assertEquals("ref_1", pastedFolder.scene.references.single().id)
	}

	@Test
	fun p1_12_workspaceObjectEditsPasteKeepsDistinctLayerIdAndPlansRecursiveSubtreeIds() = runBlocking {
		val (baseDoc, baseScene) = baseFixture()
		val doc = baseDoc.withScene(baseScene)
		val model = WorkspacePreviewBuilder().build(doc)

		// 1. Pasting an ArtMesh via WorkspaceObjectEdits must NOT rewrite its layerId back to the original layer.
		val meshPasteReq = buildJsonObject {
			putJsonArray("sources") { add("mesh:mesh_eye") }
		}
		val (pinnedMeshReq, plannedMeshResult) = WorkspaceObjectEdits.planned(WorkspaceObjectEdits.PASTE, model, meshPasteReq)
		val pastedMeshId = plannedMeshResult.getValue("ids").jsonObject.getValue("mesh:mesh_eye").jsonPrimitive.content
		val afterMeshPaste = WorkspaceObjectEdits.apply(WorkspaceDocumentOperation(WorkspaceObjectEdits.PASTE, pinnedMeshReq), doc, model)
		val copiedMesh = afterMeshPaste.scene.requireMesh(pastedMeshId)
		assertNotEquals("layer_eye", copiedMesh.layerId, "Pasted mesh must NOT share original layerId")
		assertEquals(AssetId("asset_eye"), copiedMesh.assetId)
		assertEquals(doc.assets.assets.size, afterMeshPaste.assets.assets.size, "Same-doc paste creates 0 new assets")

		// Deleting original CanvasLayer `layer_eye` must delete ONLY `mesh_eye`, NEVER `pastedMeshId`!
		val afterLayerDel = SceneDeleteMutation.delete(afterMeshPaste, afterMeshPaste.scene, listOf(SceneDeleteTarget.CanvasLayer("layer_eye")))
		assertNull(afterLayerDel.scene.mesh("mesh_eye"))
		assertNotNull(afterLayerDel.scene.mesh(pastedMeshId), "Deleting original layer must NEVER delete pasted copy")

		// 2. Legacy shared-layerId safeguard: deleting CanvasLayer detaches secondary shared-layerId copy instead of deleting it.
		val legacySharedScene = baseScene.copy(
			meshes = baseScene.meshes + baseScene.requireMesh("mesh_eye").copy(id = "mesh_eye_legacy_copy", layerId = "layer_eye"),
		)
		val afterLegacyDel = SceneDeleteMutation.delete(doc, legacySharedScene, listOf(SceneDeleteTarget.CanvasLayer("layer_eye")))
		assertNull(afterLegacyDel.scene.mesh("mesh_eye"))
		val survivingLegacyCopy = assertNotNull(afterLegacyDel.scene.mesh("mesh_eye_legacy_copy"))
		assertNull(survivingLegacyCopy.layerId)

		// 3. planUnifiedPaste returns ALL recursively cloned child IDs for Deformer & Part subtrees + paths.
		val deformerPasteReq = buildJsonObject {
			putJsonArray("sources") { add("rotation:rot_head") }
		}
		val (pinnedDefReq, plannedDefRes) = WorkspaceObjectEdits.planned(WorkspaceObjectEdits.PASTE, model, deformerPasteReq)
		val defIds = plannedDefRes.getValue("ids").jsonObject.mapValues { it.value.jsonPrimitive.content }
		assertTrue("rotation:rot_head" in defIds)
		assertTrue("warp:warp_eye" in defIds, "Deformer subtree plan must include child warp")
		assertTrue("mesh:mesh_face" in defIds, "Deformer subtree plan must include child mesh_face")
		assertTrue("mesh:mesh_eye" in defIds, "Deformer subtree plan must include grandchild mesh_eye")
		val defPaths = plannedDefRes.getValue("paths").jsonObject.mapValues { it.value.jsonPrimitive.content }
		assertTrue("path:path_eye" in defPaths, "Deformer subtree plan must include cloned deform paths")

		val afterDefPaste = WorkspaceObjectEdits.apply(WorkspaceDocumentOperation(WorkspaceObjectEdits.PASTE, pinnedDefReq), doc, model)
		for (expectedId in defIds.values) {
			val exists = afterDefPaste.scene.deformer(expectedId) != null ||
				afterDefPaste.scene.mesh(expectedId) != null ||
				afterDefPaste.scene.part(expectedId) != null
			assertTrue(exists, "Planned subtree ID $expectedId must exist in scene after paste")
		}
	}

	@Test
	fun p1_13_reparentRotationPreservesChannelOnlyKeyformsAndAllFlipParityCombinations() {
		val (doc, _) = baseFixture()
		val evaluator = RigDeformationEvaluator()

		// 1. Pure channel-only keyform on child Rotation must NOT be polluted with originX/Y/angle/scale.
		val parentRot = RotationDeformerNode("rot_p", "Parent", originX = 40f, originY = 30f, baseAngle = 25f, angle = 10f, scale = 1.5f, flipX = true, flipY = false)
		val childRot = RotationDeformerNode("rot_c", "Child", parentDeformerId = "rot_p", originX = 8f, originY = -6f, baseAngle = 15f, angle = 20f, scale = 0.8f, flipX = false, flipY = true)
		val channelOnlyKf = SceneKeyformEntry(
			targetKind = SceneKeyformTargetKind.ROTATION,
			targetId = "rot_c",
			coordinate = mapOf("ParamFade" to 1f),
			opacity = 0.25f,
		)
		val channelScene = SceneState(
			canvasWidth = 200,
			canvasHeight = 200,
			deformers = listOf(parentRot, childRot),
			parameters = listOf(SceneParameterNode("ParamFade", "Fade", 0f, 1f, 0f)),
			keyforms = listOf(channelOnlyKf),
		)
		val afterChannelReparent = SceneDeleteMutation.delete(
			doc,
			channelScene,
			listOf(SceneDeleteTarget.Deformer("rot_p", DeformerDeleteMode.REPARENT_CHILDREN)),
		).scene
		val keptKf = afterChannelReparent.keyforms.single { it.targetId == "rot_c" }
		assertNull(keptKf.originX, "Pure channel-only keyform must keep originX=null")
		assertNull(keptKf.originY, "Pure channel-only keyform must keep originY=null")
		assertNull(keptKf.angle, "Pure channel-only keyform must keep angle=null")
		assertNull(keptKf.scale, "Pure channel-only keyform must keep scale=null")
		assertEquals(0.25f, keptKf.opacity)
		val compiledRot = SceneStateMapper.toPuppetModel(afterChannelReparent).deformers.single { it.id.raw == "rot_c" } as Deformer.Rotation
		assertTrue(compiledRot.geometryGrid!!.axes.isEmpty(), "Channel-only keyform must not turn Rotation geometryGrid into a ParamFade-bound grid")

		// 2. Exhaustive 16-case flipX/flipY parity & angle composition check (at rest + keyed pose!).
		val mesh = ArtMeshNode(
			id = "m_leaf",
			name = "Leaf",
			assetId = AssetId("asset_eye"),
			layerId = "layer_eye",
			restPositions = floatArrayOf(3f, -2f, 17f, 5f, -4f, 19f),
			assetUvs = floatArrayOf(0f, 0f, 16f, 0f, 0f, 16f),
			indices = intArrayOf(0, 1, 2),
			parentDeformerId = "rot_c",
		)
		for (pFx in listOf(false, true)) {
			for (pFy in listOf(false, true)) {
				for (cFx in listOf(false, true)) {
					for (cFy in listOf(false, true)) {
						val pNode = RotationDeformerNode(
							"rot_p", "P",
							originX = 45f, originY = 25f,
							baseAngle = 12f, angle = 37f, scale = 1.4f,
							flipX = pFx, flipY = pFy,
						)
						val cNode = RotationDeformerNode(
							"rot_c", "C",
							parentDeformerId = "rot_p",
							originX = 9f, originY = -7f,
							baseAngle = 18f, angle = -22f, scale = 0.75f,
							flipX = cFx, flipY = cFy,
						)
						val scene = SceneState(
							canvasWidth = 256,
							canvasHeight = 256,
							deformers = listOf(pNode, cNode),
							meshes = listOf(mesh),
							parameters = listOf(SceneParameterNode("ParamT", "T", 0f, 1f, 0f)),
							keyforms = listOf(
								SceneKeyformEntry(SceneKeyformTargetKind.ROTATION, "rot_c", mapOf("ParamT" to 0f), originX = 9f, originY = -7f, angle = -22f, scale = 0.75f),
								SceneKeyformEntry(SceneKeyformTargetKind.ROTATION, "rot_c", mapOf("ParamT" to 1f), originX = 14f, originY = 5f, angle = 41f, scale = 1.25f),
								SceneKeyformEntry(SceneKeyformTargetKind.ROTATION, "rot_c", mapOf("ParamT" to 0f), flipX = cFx, flipY = cFy),
								SceneKeyformEntry(SceneKeyformTargetKind.ROTATION, "rot_c", mapOf("ParamT" to 1f), flipX = !cFx, flipY = cFy),
							),
						)
						val beforePuppet = SceneStateMapper.toPuppetModel(scene)
						val afterScene = SceneDeleteMutation.delete(
							doc,
							scene,
							listOf(SceneDeleteTarget.Deformer("rot_p", DeformerDeleteMode.REPARENT_CHILDREN)),
						).scene
						val afterPuppet = SceneStateMapper.toPuppetModel(afterScene)
						for (t in listOf(0f, 1f)) {
							val pose = mapOf(ParameterId("ParamT") to t)
							val expected = assertNotNull(evaluator.evaluate(beforePuppet, pose).worldPositions[DrawableId("m_leaf")])
							val actual = assertNotNull(evaluator.evaluate(afterPuppet, pose).worldPositions[DrawableId("m_leaf")])
							for (i in expected.indices) {
								assertEquals(
									expected[i],
									actual[i],
									1e-2f,
									"Mismatch for pFx=$pFx pFy=$pFy cFx=$cFx cFy=$cFy t=$t idx=$i",
								)
							}
						}
					}
				}
			}
		}
	}

	@Test
	fun p1_14_rigExtensionsGuardInfluencesOnTopologyEditPruneSurfaceSlicesAndRoundtripClipboard() {
		val (doc, baseScene) = baseFixture()
		val blendParam = Parameter(ParameterId("ParamPuff"), "Puff", 0f, 1f, 0f, kind = ParameterKind.BLEND_SHAPE, keys = listOf(0f, 0.5f, 1f))
		val influence = DeformInfluence(
			source = InfluenceSource.DeformerChain(DeformerId("rot_head")),
			weights = floatArrayOf(1f, 0.5f, 0.5f, 0f),
			blendMode = InfluenceBlendMode.WEIGHTED_SUM,
			sourceRestPositions = floatArrayOf(0f, 0f, 16f, 0f, 16f, 16f, 0f, 16f),
		)
		val meshBlend = BlendShapeBinding(
			parameterId = blendParam.id,
			keys = floatArrayOf(0f, 1f),
			neutralIndex = 0,
			forms = listOf(null, MeshForm(floatArrayOf(1f, 0f, 1f, 0f, 1f, 0f, 1f, 0f))),
		)
		val slice = SurfaceSlice(
			id = DrawableId("slice_eye_top"),
			name = "EyeTopSlice",
			meshId = DrawableId("mesh_eye"),
			indices = intArrayOf(0, 1, 2),
			partId = PartId("part_head"),
			drawOrder = 520f,
			opacity = 0.9f,
		)
		val extDrawable = Drawable(
			id = DrawableId("mesh_eye"),
			name = "mesh_eye",
			parentDeformerId = DeformerId("warp_eye"),
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = DrawableMesh(
				positions = floatArrayOf(0f, 0f, 16f, 0f, 16f, 16f, 0f, 16f),
				uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
				indices = intArrayOf(0, 1, 2, 0, 2, 3),
			),
			geometryGrid = null,
			blendShapes = listOf(meshBlend),
			influences = listOf(influence),
			multiplyColor = ColorRgb(0.8f, 0.7f, 0.6f),
			screenColor = ColorRgb(0.1f, 0.2f, 0.3f),
			alphaBlendMode = AlphaBlendMode.Atop,
			culling = true,
		)
		val extPart = Part(
			id = PartId("part_head"),
			name = "Head",
			children = emptyList(),
			drawOrder = 610,
			composite = PartComposite(opacity = 0.75f, multiplyColor = ColorRgb(0.9f, 0.8f, 0.7f)),
		)
		val extPuppet = PuppetModel(
			parameters = listOf(blendParam),
			parts = listOf(extPart),
			deformers = emptyList(),
			drawables = listOf(extDrawable),
			rootChildren = emptyList(),
			rootPartId = null,
			surfaceSlices = listOf(slice),
			canvasWidth = 64f,
			canvasHeight = 64f,
		)
		val encodedExt = SceneStateMapper.encodeRigExtensions(extPuppet, emptyList())
		val sceneWithExt = baseScene.copy(
			parameters = baseScene.parameters + SceneParameterNode("ParamPuff", "Puff", 0f, 1f, 0f, kind = "BLEND_SHAPE"),
			authoredVirtualBones = encodedExt,
		)

		// 1. Matching topology restores influences & blendShapes cleanly.
		val compiledMatching = SceneStateMapper.toPuppetModel(sceneWithExt)
		val eyeMatching = compiledMatching.drawables.single { it.id.raw == "mesh_eye" }
		assertEquals(1, eyeMatching.influences.size)
		assertEquals(1, eyeMatching.blendShapes.size)
		assertEquals(1, compiledMatching.surfaceSlices.size)

		// 2. Topology edit (vertex count 4 -> 3) MUST guard influences & blendShapes so stale per-vertex data is dropped.
		val editedTopologyScene = sceneWithExt.updateMesh("mesh_eye") { m ->
			m.copy(
				restPositions = floatArrayOf(0f, 0f, 16f, 0f, 8f, 16f),
				assetUvs = floatArrayOf(0f, 0f, 16f, 0f, 8f, 16f),
				indices = intArrayOf(0, 1, 2),
			)
		}
		val compiledAfterTopoEdit = SceneStateMapper.toPuppetModel(editedTopologyScene)
		val eyeAfterTopo = compiledAfterTopoEdit.drawables.single { it.id.raw == "mesh_eye" }
		assertTrue(eyeAfterTopo.influences.isEmpty(), "Per-vertex influences must be dropped when mesh vertex count changes")
		assertTrue(eyeAfterTopo.blendShapes.isEmpty(), "Per-vertex blendShapes must be dropped when mesh vertex count changes")
		assertEquals(ColorRgb(0.8f, 0.7f, 0.6f), eyeAfterTopo.multiplyColor, "Non-topology extensions remain intact")

		// 3. SceneState.removeMeshes prunes surfaceSlices referencing deleted meshes (no leak into toPuppetModel/toBuiltRig).
		val afterRemoveEye = sceneWithExt.removeMeshes(setOf("mesh_eye"))
		val compiledAfterRemove = SceneStateMapper.toPuppetModel(afterRemoveEye)
		assertTrue(compiledAfterRemove.surfaceSlices.isEmpty(), "removeMeshes must prune surfaceSlices referencing deleted mesh")
		val builtAfterRemove = SceneStateMapper.toBuiltRig(afterRemoveEye)
		assertFalse("slice_eye_top" in builtAfterRemove.pageByDrawableId, "Deleted slice must not leak into pageByDrawableId")

		// 4. UnifiedClipboardEngine Copy+Paste AND Cut+Paste preserve and remap rigir_ext: extensions!
		val clip = UnifiedClipboardEngine()
		clip.copy("proj-a", doc, sceneWithExt, listOf(ClipboardSelection.Part("part_head")))
		val pastedSame = clip.paste("proj-a", doc, sceneWithExt)
		val newEyeId = pastedSame.pastedMeshIds.getValue("mesh_eye")
		val newPartId = pastedSame.pastedPartIds.getValue("part_head")
		val newRotId = pastedSame.pastedDeformerIds.getValue("rot_head")
		val pastedPuppet = SceneStateMapper.toPuppetModel(pastedSame.scene)
		val pastedEye = pastedPuppet.drawables.single { it.id.raw == newEyeId }
		assertEquals(1, pastedEye.blendShapes.size, "Copy+Paste must preserve ArtMesh blendShapes")
		assertEquals(1, pastedEye.influences.size, "Copy+Paste must preserve ArtMesh influences")
		assertEquals(
			InfluenceSource.DeformerChain(DeformerId(newRotId)),
			pastedEye.influences.single().source,
			"Copy+Paste must remap influence DeformerChain source to cloned deformer ID",
		)
		assertEquals(ColorRgb(0.8f, 0.7f, 0.6f), pastedEye.multiplyColor)
		assertEquals(AlphaBlendMode.Atop, pastedEye.alphaBlendMode)
		assertTrue(pastedEye.culling)
		val pastedPart = pastedPuppet.parts.single { it.id.raw == newPartId }
		assertEquals(610, pastedPart.drawOrder)
		assertEquals(0.75f, pastedPart.composite.opacity, 1e-4f)
		assertTrue(
			pastedPuppet.surfaceSlices.any { it.meshId.raw == newEyeId },
			"Copy+Paste must clone and remap surfaceSlices to copied host mesh",
		)

		// Cut + Paste restores extensions cleanly.
		val cut = clip.cut("proj-a", doc, sceneWithExt, listOf(ClipboardSelection.Mesh("mesh_eye")))
		assertTrue(SceneStateMapper.toPuppetModel(cut.scene).surfaceSlices.isEmpty())
		val restored = clip.paste("proj-a", cut.document, cut.scene)
		val restoredPuppet = SceneStateMapper.toPuppetModel(restored.scene)
		val restoredEye = restoredPuppet.drawables.single { it.id.raw == "mesh_eye" }
		assertEquals(1, restoredEye.blendShapes.size)
		assertEquals(1, restoredEye.influences.size)
		assertEquals(1, restoredPuppet.surfaceSlices.size)
		assertEquals(DrawableId("mesh_eye"), restoredPuppet.surfaceSlices.single().meshId)
	}
}
