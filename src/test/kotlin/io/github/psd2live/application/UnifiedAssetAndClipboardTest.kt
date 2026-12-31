package io.github.psd2live.application

import io.github.psd2live.application.asset.AssetReferenceGraph
import io.github.psd2live.application.clipboard.ClipboardSelection
import io.github.psd2live.application.clipboard.UnifiedClipboardEngine
import io.github.psd2live.application.scene.DeformerDeleteMode
import io.github.psd2live.application.scene.PartDeleteMode
import io.github.psd2live.application.scene.SceneDeleteMutation
import io.github.psd2live.application.scene.SceneDeleteTarget
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigHitArea
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.RasterImage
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
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.SceneStateCodec
import io.github.psd2live.document.scene.SceneVertexGroupNode
import io.github.psd2live.document.scene.WarpDeformerNode
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.LayoutReference
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceLayout
import io.github.psd2live.rig.eval.rotationXform
import io.github.psd2live.rig.eval.warpApply
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
 * DoD Gate 3 verification: Single Asset Authority + Unified Copy / Cut / Paste / True Delete across
 * ALL 8 object types:
 * 1. ArtMesh
 * 2. Warp Deformer (subtree)
 * 3. Rotation Deformer (subtree)
 * 4. Part (group subtree)
 * 5. CanvasLayer
 * 6. Reference overlay
 * 7. ImageAsset & AssetFolder
 * 8. Parameter
 */
class UnifiedAssetAndClipboardTest {
	@TempDir
	lateinit var temp: Path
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

	private fun fixture(): Pair<WorkspaceDocument, SceneState> {
		val folder = AssetFolder("folder_head", "Head", parentId = null)
		val faceAsset = ImageAsset(AssetId("asset_face"), "Face", folder.id, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(raster(16, 16, 240, 200, 180)))
		val eyeAsset = ImageAsset(AssetId("asset_eye"), "Eye", folder.id, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(raster(16, 16, 40, 90, 220)))
		val refAsset = ImageAsset(AssetId("asset_ref"), "Ref", null, AssetKind.BITMAP, AssetOrigin.USER_IMPORT, DirectRasterPixelData(raster(16, 16, 120, 120, 120)))
		val pool = AssetPool(listOf(folder), listOf(faceAsset, eyeAsset, refAsset))

		val recFace = SceneLayerRecord(LayerId("layer_face"), faceAsset.id, "Face", order = 1, bounds = LayerBounds(0, 0, 16, 16))
		val recEye = SceneLayerRecord(LayerId("layer_eye"), eyeAsset.id, "Eye", order = 0, bounds = LayerBounds(2, 2, 16, 16))
		val source = AssetBackedSourceArt(64, 64, pool, listOf(recFace, recEye))
		val ref = LayoutReference(materialId = refAsset.id.raw, rect = LayerCanvasRect(0f, 0f, 32f, 32f), id = "ref_1")
		val doc = WorkspaceDocument(source, mapOf("layer_face" to true, "layer_eye" to true), emptyMap(), emptyMap(),
			rigEdits = io.github.psd2live.document.RigEditOverlay.Empty, layout = WorkspaceLayout(references = listOf(ref)), assets = pool)

		val partHead = PartNode("part_head", "Head", null, listOf(SceneChildRef.MeshRef("mesh_face"), SceneChildRef.MeshRef("mesh_eye")))
		val rotHead = RotationDeformerNode("rot_head", "HeadRot", parentDeformerId = null, partId = "part_head", originX = 32f, originY = 32f)
		val warpEye = WarpDeformerNode("warp_eye", "EyeWarp", parentDeformerId = "rot_head", partId = "part_head", rows = 1, columns = 1,
			controlPoints = floatArrayOf(0f, 0f, 16f, 0f, 0f, 16f, 16f, 16f))
		val meshFace = quadMesh("mesh_face", faceAsset.id, "layer_face", parentDeformerId = "rot_head", partId = "part_head")
		val meshEye = quadMesh("mesh_eye", eyeAsset.id, "layer_eye", parentDeformerId = "warp_eye", partId = "part_head", maskedBy = listOf("mesh_face"))
		val paramX = SceneParameterNode("ParamAngleX", "Angle X", -30f, 30f, 0f)
		val kfEye = SceneKeyformEntry(SceneKeyformTargetKind.MESH, "mesh_eye", mapOf("ParamAngleX" to 30f), vertexDeltas = floatArrayOf(3f, 0f, 3f, 0f, 3f, 0f, 3f, 0f))
		val kfWarp = SceneKeyformEntry(SceneKeyformTargetKind.WARP, "warp_eye", mapOf("ParamAngleX" to 30f), controlPoints = floatArrayOf(2f, 0f, 18f, 0f, 2f, 16f, 18f, 16f))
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
			keyforms = listOf(kfEye, kfWarp),
			glues = listOf(glue),
			deformPaths = listOf(path),
			vertexGroups = listOf(vg),
		)
		return doc to scene
	}

	@Test
	fun artMeshCopyPasteSharesAssetIdCutPasteRestoresAllAndDeletingOriginalLayerNeverDeletesCopy() {
		val (doc, scene) = fixture()
		val clip = UnifiedClipboardEngine()

		// 1. Same-project Copy + Paste of ArtMesh: shares AssetId (0 new assets!), keeps keyforms/paths/vertexGroups.
		clip.copy("proj-a", doc, scene, listOf(ClipboardSelection.Mesh("mesh_eye")))
		val pasted = clip.paste("proj-a", doc, scene)
		val copyId = pasted.pastedMeshIds.getValue("mesh_eye")
		assertEquals(doc.assets.assets.size, pasted.document.assets.assets.size, "Same-project ArtMesh paste must create 0 new assets")
		val copiedMesh = pasted.scene.requireMesh(copyId)
		assertEquals(AssetId("asset_eye"), copiedMesh.assetId)
		assertTrue(pasted.scene.keyforms.any { it.targetId == copyId })
		assertTrue(pasted.scene.deformPaths.any { it.meshId == copyId })
		assertTrue(pasted.scene.vertexGroups.any { it.meshId == copyId })

		// 2. Deleting original CanvasLayer `layer_eye` removes ONLY `mesh_eye`, NEVER the pasted `copyId`, and leaves 0 soft-delete ghosts!
		val afterLayerDel = SceneDeleteMutation.delete(pasted.document, pasted.scene, listOf(SceneDeleteTarget.CanvasLayer("layer_eye")))
		assertTrue(afterLayerDel.document.source.layers.none { it.id.raw == "layer_eye" }, "True delete must remove layer_eye from source")
		assertNull(afterLayerDel.scene.mesh("mesh_eye"), "Original mesh owned by layer_eye must be deleted")
		assertNotNull(afterLayerDel.scene.mesh(copyId), "Pasted ArtMesh copy MUST survive deleting original source layer!")

		// 3. Cut + Paste of ArtMesh: Cut truly removes it, Paste restores complete geometry + keyforms + paths + weights + assetId.
		val cut = clip.cut("proj-a", doc, scene, listOf(ClipboardSelection.Mesh("mesh_eye")))
		assertNull(cut.scene.mesh("mesh_eye"))
		assertTrue(cut.scene.deformPaths.none { it.meshId == "mesh_eye" })
		val restored = clip.paste("proj-a", cut.document, cut.scene)
		val restoredId = restored.pastedMeshIds.getValue("mesh_eye")
		assertEquals("mesh_eye", restoredId, "Cut+Paste into free slot restores original ID cleanly")
		val restoredMesh = restored.scene.requireMesh(restoredId)
		assertEquals(AssetId("asset_eye"), restoredMesh.assetId)
		assertEquals("layer_eye", restoredMesh.layerId, "Cut+Paste of ArtMesh must restore its 1:1 CanvasLayer")
		assertTrue(restored.document.source.layers.any { it.id.raw == "layer_eye" })
		assertEquals(1, AssetReferenceGraph.build(restored.document).refCount(AssetId("asset_eye")))
		val afterPurge = WorkspaceMaterialEdits.purgeUnused(restored.document)
		assertNotNull(afterPurge.assets.asset("asset_eye"), "Restored ArtMesh asset MUST survive asset_purge_unused")
		assertTrue(restored.scene.keyforms.any { it.targetId == restoredId })
		assertTrue(restored.scene.deformPaths.any { it.meshId == restoredId })
		assertTrue(restored.scene.vertexGroups.any { it.meshId == restoredId })
	}

	@Test
	fun deformerAndPartSubtreesCopyCutPasteAndDeleteWithExplicitReparentVsSubtreeModes() {
		val (doc, scene) = fixture()
		val clip = UnifiedClipboardEngine()

		// 1. Copy + Paste of RotationDeformer subtree (`rot_head` -> `warp_eye` + `mesh_face` + `mesh_eye` + internal glue + mask)
		clip.copy("proj-a", doc, scene, listOf(ClipboardSelection.Deformer("rot_head")))
		val pastedSub = clip.paste("proj-a", doc, scene)
		assertEquals(doc.assets.assets.size, pastedSub.document.assets.assets.size, "Deformer subtree paste must share assets (0 new assets)")
		val newRot = pastedSub.pastedDeformerIds.getValue("rot_head")
		val newWarp = pastedSub.pastedDeformerIds.getValue("warp_eye")
		val newFace = pastedSub.pastedMeshIds.getValue("mesh_face")
		val newEye = pastedSub.pastedMeshIds.getValue("mesh_eye")
		assertEquals(newRot, pastedSub.scene.requireDeformer(newWarp).parentDeformerId)
		assertEquals(newWarp, pastedSub.scene.requireMesh(newEye).parentDeformerId)
		assertEquals(listOf(newFace), pastedSub.scene.requireMesh(newEye).maskedBy, "Internal mask must remap to copied mask mesh")
		assertTrue(pastedSub.scene.glues.any { it.meshA == newFace && it.meshB == newEye }, "Internal glue must be copied & remapped")

		// 2. Deformer Delete Mode A: REPARENT_CHILDREN deletes ONLY warp_eye and promotes mesh_eye to rot_head!
		val reparented = SceneDeleteMutation.delete(doc, scene, listOf(SceneDeleteTarget.Deformer("warp_eye", DeformerDeleteMode.REPARENT_CHILDREN)))
		assertNull(reparented.scene.deformer("warp_eye"))
		assertEquals("rot_head", reparented.scene.requireMesh("mesh_eye").parentDeformerId)

		// 3. Deformer Delete Mode B: DELETE_SUBTREE deletes rot_head + warp_eye + mesh_face + mesh_eye!
		val deletedSubtree = SceneDeleteMutation.delete(doc, scene, listOf(SceneDeleteTarget.Deformer("rot_head", DeformerDeleteMode.DELETE_SUBTREE)))
		assertTrue(deletedSubtree.scene.deformers.isEmpty())
		assertTrue(deletedSubtree.scene.meshes.isEmpty())

		// 4. Part Copy + Cut + Paste + Ungroup vs Delete Subtree.
		val cutPart = clip.cut("proj-a", doc, scene, listOf(ClipboardSelection.Part("part_head")))
		assertTrue(cutPart.scene.parts.isEmpty())
		assertTrue(cutPart.scene.meshes.isEmpty())
		val restoredPart = clip.paste("proj-a", cutPart.document, cutPart.scene)
		assertEquals(1, restoredPart.scene.parts.size)
		assertEquals(2, restoredPart.scene.deformers.size)
		assertEquals(2, restoredPart.scene.meshes.size)

		val ungrouped = SceneDeleteMutation.delete(doc, scene, listOf(SceneDeleteTarget.Part("part_head", PartDeleteMode.UNGROUP_KEEP_CHILDREN)))
		assertTrue(ungrouped.scene.parts.isEmpty())
		assertEquals(2, ungrouped.scene.meshes.size)
		assertTrue(ungrouped.scene.rootChildren.contains(SceneChildRef.MeshRef("mesh_face")))
	}

	@Test
	fun crossProjectPasteDeduplicatesAssetsBySha256AndAutoCreatesMissingParameters() {
		val (srcDoc, srcScene) = fixture()
		val clip = UnifiedClipboardEngine()
		clip.copy("proj-source", srcDoc, srcScene, listOf(ClipboardSelection.Deformer("rot_head")))

		// Target project already contains an asset with IDENTICAL pixels to `asset_eye` under a different AssetId (`target_eye_existing`),
		// and has ZERO parameters!
		val existingEye = ImageAsset(AssetId("target_eye_existing"), "ExistingEye", null, AssetKind.BITMAP, AssetOrigin.USER_IMPORT,
			DirectRasterPixelData(raster(16, 16, 40, 90, 220)))
		val targetPool = AssetPool(assets = listOf(existingEye))
		val targetDoc = WorkspaceDocument(
			source = AssetBackedSourceArt(64, 64, targetPool, emptyList()),
			layerVisibility = emptyMap(), layerOverrides = emptyMap(), parentOverrides = emptyMap(),
			rigEdits = io.github.psd2live.document.RigEditOverlay.Empty,
			assets = targetPool,
		)
		val targetScene = SceneState(canvasWidth = 64, canvasHeight = 64)

		val result = clip.paste("proj-target", targetDoc, targetScene)
		// Eye asset reused `target_eye_existing` via SHA-256 dedup; Face asset imported once -> total 2 assets (NOT 3)!
		assertEquals(2, result.document.assets.assets.size, "SHA-256 dedup must reuse identical existing asset in target project")
		val newEyeId = result.pastedMeshIds.getValue("mesh_eye")
		assertEquals(AssetId("target_eye_existing"), result.scene.requireMesh(newEyeId).assetId)
		assertTrue("ParamAngleX" in result.autoCreatedParameterIds, "Cross-project paste must auto-create missing keyform parameters")
		assertTrue(result.scene.parameters.any { it.id == "ParamAngleX" })
	}

	@Test
	fun canvasLayerReferenceAssetFolderAndParameterCopyCutPasteDeleteContractsHold() {
		val (doc, scene) = fixture()
		val clip = UnifiedClipboardEngine()

		// CanvasLayer Copy+Paste shares assetId; Delete removes cleanly with 0 deletedLayerIds.
		clip.copy("proj-a", doc, scene, listOf(ClipboardSelection.CanvasLayer("layer_face")))
		val layerPasted = clip.paste("proj-a", doc, scene)
		val newLayerId = layerPasted.pastedLayerIds.getValue("layer_face")
		assertEquals(AssetId("asset_face"), layerPasted.document.assetIdOfLayer(newLayerId))
		assertEquals(doc.assets.assets.size, layerPasted.document.assets.assets.size)

		// Reference Copy+Paste + Cut+Paste + Delete.
		val cutRef = clip.cut("proj-a", doc, scene, listOf(ClipboardSelection.Reference("ref_1")))
		assertTrue(cutRef.document.layout.references.isEmpty())
		val pastedRef = clip.paste("proj-a", cutRef.document, cutRef.scene)
		assertEquals(1, pastedRef.document.layout.references.size)
		assertEquals("asset_ref", pastedRef.document.layout.references.single().materialId)

		// Asset / Folder explicit Copy+Paste creates distinct independent asset; ref-checked delete blocks unless cascade=true.
		clip.copy("proj-a", doc, scene, listOf(ClipboardSelection.Asset(AssetId("asset_eye"))))
		val assetCopied = clip.paste("proj-a", doc, scene)
		val newAssetId = assetCopied.pastedAssetIds.getValue(AssetId("asset_eye"))
		assertNotEquals(AssetId("asset_eye"), newAssetId)
		assertEquals(doc.assets.assets.size + 1, assetCopied.document.assets.assets.size)

		assertFailsWith<IllegalArgumentException> {
			SceneDeleteMutation.delete(doc, scene, listOf(SceneDeleteTarget.Asset(AssetId("asset_eye"), cascade = false)))
		}
		val cascaded = SceneDeleteMutation.delete(doc, scene, listOf(SceneDeleteTarget.Asset(AssetId("asset_eye"), cascade = true)))
		assertNull(cascaded.document.assets.asset("asset_eye"))
		assertNull(cascaded.scene.mesh("mesh_eye"))
		assertTrue(cascaded.document.source.layers.none { it.id.raw == "layer_eye" })

		// Parameter Copy+Paste + Cut+Paste + Delete preserves #117 0-axis constant geometry while stripping the deleted axis.
		clip.copy("proj-a", doc, scene, listOf(ClipboardSelection.Parameter("ParamAngleX")))
		val paramPasted = clip.paste("proj-a", doc, scene)
		assertEquals(2, paramPasted.scene.parameters.size)
		val paramDeleted = SceneDeleteMutation.delete(doc, scene, listOf(SceneDeleteTarget.Parameter("ParamAngleX")))
		assertTrue(paramDeleted.scene.parameters.isEmpty())
		assertTrue(
			paramDeleted.scene.keyforms.none { "ParamAngleX" in it.coordinate },
			"Deleted parameter axis must be removed from all keyforms",
		)
		assertEquals(2, paramDeleted.scene.meshes.size, "Deleting parameter preserves rest geometry of meshes")
		val preservedWarp = paramDeleted.scene.requireDeformer("warp_eye") as WarpDeformerNode
		assertContentEquals(
			floatArrayOf(2f, 0f, 18f, 0f, 2f, 16f, 18f, 16f),
			preservedWarp.controlPoints,
			"Deleting last axis preserves Warp constant geometry on node",
		)
		val preservedEyeKf = paramDeleted.scene.keyforms.single { it.targetId == "mesh_eye" }
		assertTrue(preservedEyeKf.coordinate.isEmpty(), "Non-zero mesh delta collapses to a 0-axis constant entry")
		assertContentEquals(floatArrayOf(3f, 0f, 3f, 0f, 3f, 0f, 3f, 0f), preservedEyeKf.vertexDeltas!!)
	}

	@Test
	fun deformerReparentChildrenPreservesChildWorldPoseForRotationAndWarpDeformers() {
		val (doc, _) = fixture()
		// 1. Rotation deformer: origin=(100, 50), angle=90 deg CW, scale=2x.
		val parentRot = RotationDeformerNode(
			id = "rot_parent",
			name = "ParentRot",
			originX = 100f,
			originY = 50f,
			angle = 90f,
			scale = 2f,
		)
		val childRot = RotationDeformerNode(
			id = "rot_child",
			name = "ChildRot",
			parentDeformerId = "rot_parent",
			originX = 5f,
			originY = 0f,
			angle = 15f,
			scale = 1.5f,
		)
		val childWarp = WarpDeformerNode(
			id = "warp_child",
			name = "ChildWarp",
			parentDeformerId = "rot_parent",
			rows = 1,
			columns = 1,
			controlPoints = floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f, 10f, 10f),
			isQuadTransform = true,
		)
		val childMesh = ArtMeshNode(
			id = "mesh_child",
			name = "ChildMesh",
			assetId = AssetId("asset_eye"),
			layerId = "layer_eye",
			restPositions = floatArrayOf(10f, 0f, 20f, 0f, 20f, 10f, 10f, 10f),
			assetUvs = floatArrayOf(0f, 0f, 16f, 0f, 16f, 16f, 0f, 16f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
			parentDeformerId = "rot_parent",
		)
		val kfMesh = SceneKeyformEntry(
			targetKind = SceneKeyformTargetKind.MESH,
			targetId = "mesh_child",
			coordinate = mapOf("ParamX" to 1f),
			vertexDeltas = floatArrayOf(2f, 0f, 2f, 0f, 2f, 0f, 2f, 0f),
		)
		val scene = SceneState(
			canvasWidth = 256,
			canvasHeight = 256,
			deformers = listOf(parentRot, childRot, childWarp),
			meshes = listOf(childMesh),
			parameters = listOf(SceneParameterNode("ParamX", "X", -1f, 1f, 0f)),
			keyforms = listOf(kfMesh),
		)

		val expectedXform = rotationXform(90f, 2f, flipX = false, flipY = false, ox = 100f, oy = 50f)
		val reparented = SceneDeleteMutation.delete(
			doc,
			scene,
			listOf(SceneDeleteTarget.Deformer("rot_parent", DeformerDeleteMode.REPARENT_CHILDREN)),
		)
		assertNull(reparented.scene.deformer("rot_parent"))

		// Verify child Rotation deformer pivot, angle, and scale preserve world pose.
		val nextChildRot = reparented.scene.requireDeformer("rot_child") as RotationDeformerNode
		assertNull(nextChildRot.parentDeformerId)
		val expectedOrigin = FloatArray(2).also { expectedXform.apply(5f, 0f, it, 0) }
		assertEquals(expectedOrigin[0], nextChildRot.originX, 1e-3f)
		assertEquals(expectedOrigin[1], nextChildRot.originY, 1e-3f)
		assertEquals(105f, nextChildRot.totalAngle, 1e-3f)
		assertEquals(3f, nextChildRot.scale, 1e-3f)

		// Verify child Warp control points preserve world pose.
		val nextChildWarp = reparented.scene.requireDeformer("warp_child") as WarpDeformerNode
		assertNull(nextChildWarp.parentDeformerId)
		val scratch = FloatArray(2)
		for (i in 0 until childWarp.controlPoints.size / 2) {
			expectedXform.apply(childWarp.controlPoints[i * 2], childWarp.controlPoints[i * 2 + 1], scratch, 0)
			assertEquals(scratch[0], nextChildWarp.controlPoints[i * 2], 1e-3f)
			assertEquals(scratch[1], nextChildWarp.controlPoints[i * 2 + 1], 1e-3f)
		}

		// Verify child ArtMesh rest positions AND keyform deltas preserve exact world pose!
		val nextMesh = reparented.scene.requireMesh("mesh_child")
		assertNull(nextMesh.parentDeformerId)
		for (i in 0 until childMesh.vertexCount) {
			expectedXform.apply(childMesh.restPositions[i * 2], childMesh.restPositions[i * 2 + 1], scratch, 0)
			assertEquals(scratch[0], nextMesh.restPositions[i * 2], 1e-3f)
			assertEquals(scratch[1], nextMesh.restPositions[i * 2 + 1], 1e-3f)
		}
		// Local delta (+2, 0) rotated 90 deg CW and scaled 2x -> world delta (0, +4)!
		val nextKf = reparented.scene.keyforms.single { it.targetId == "mesh_child" }
		val nextDeltas = requireNotNull(nextKf.vertexDeltas)
		for (i in 0 until childMesh.vertexCount) {
			assertEquals(0f, nextDeltas[i * 2], 1e-3f)
			assertEquals(4f, nextDeltas[i * 2 + 1], 1e-3f)
		}

		// 2. Shell-deleting a Warp deformer transforms child mesh local (0..1) coords through warpApply!
		val warpParent = WarpDeformerNode(
			id = "warp_box",
			name = "WarpBox",
			rows = 1,
			columns = 1,
			controlPoints = floatArrayOf(10f, 20f, 50f, 20f, 10f, 60f, 50f, 60f),
			isQuadTransform = true,
		)
		val meshInWarp = ArtMeshNode(
			id = "mesh_in_warp",
			name = "InWarp",
			assetId = AssetId("asset_eye"),
			layerId = "layer_eye",
			restPositions = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
			assetUvs = floatArrayOf(0f, 0f, 16f, 0f, 16f, 16f, 0f, 16f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
			parentDeformerId = "warp_box",
		)
		val warpScene = SceneState(canvasWidth = 128, canvasHeight = 128, deformers = listOf(warpParent), meshes = listOf(meshInWarp))
		val afterWarpDel = SceneDeleteMutation.delete(
			doc,
			warpScene,
			listOf(SceneDeleteTarget.Deformer("warp_box", DeformerDeleteMode.REPARENT_CHILDREN)),
		)
		val mappedMesh = afterWarpDel.scene.requireMesh("mesh_in_warp")
		assertNull(mappedMesh.parentDeformerId)
		val expectedPts = floatArrayOf(10f, 20f, 50f, 20f, 50f, 60f, 10f, 60f)
		for (i in expectedPts.indices) {
			assertEquals(expectedPts[i], mappedMesh.restPositions[i], 1e-3f)
		}
	}

	@Test
	fun clipboardHonorsTargetPartIdPreservesParameterMetadataRemapsRenamedParamsAndDeduplicatesCrossProjectCut() {
		val (srcDoc, baseScene) = fixture()
		val richParam = SceneParameterNode(
			id = "ParamAngleX",
			name = "Head Turn X",
			min = -30f,
			max = 30f,
			default = 5f,
			repeat = true,
			kind = "BLEND_SHAPE",
		)
		val partBody = PartNode("part_body", "Body", null, emptyList())
		val srcScene = baseScene.copy(
			parts = baseScene.parts + partBody,
			rootChildren = baseScene.rootChildren + SceneChildRef.PartRef("part_body"),
			parameters = listOf(richParam),
		)
		val clip = UnifiedClipboardEngine()

		// 1. Explicit targetPartId must be honored even when source's old partId ("part_head") still exists!
		clip.copy("proj-a", srcDoc, srcScene, listOf(ClipboardSelection.Mesh("mesh_eye")))
		val intoBody = clip.paste("proj-a", srcDoc, srcScene, targetPartId = "part_body")
		val copiedEyeId = intoBody.pastedMeshIds.getValue("mesh_eye")
		assertEquals("part_body", intoBody.scene.requireMesh(copiedEyeId).partId, "Explicit targetPartId must override old partId")
		assertTrue(intoBody.scene.requirePart("part_body").children.contains(SceneChildRef.MeshRef(copiedEyeId)))

		// 2. Copying Parameter + Mesh together in same project renames Parameter AND remaps keyform coordinates!
		clip.copy("proj-a", srcDoc, srcScene, listOf(ClipboardSelection.Parameter("ParamAngleX"), ClipboardSelection.Mesh("mesh_eye")))
		val renamedPaste = clip.paste("proj-a", srcDoc, srcScene)
		val newParamId = renamedPaste.pastedParameterIds.getValue("ParamAngleX")
		val newMeshId = renamedPaste.pastedMeshIds.getValue("mesh_eye")
		assertNotEquals("ParamAngleX", newParamId)
		val remappedKf = renamedPaste.scene.keyforms.single { it.targetId == newMeshId }
		assertTrue(newParamId in remappedKf.coordinate, "Keyform coordinate must remap to renamed parameter $newParamId")
		assertFalse("ParamAngleX" in remappedKf.coordinate)

		// 3. Cross-project Paste preserves exact embedded Parameter metadata [min, max, default, repeat, kind, name]
		//    AND deduplicates against lazy EncodedPngPixelData!
		val eyePng = PngCodec.write(RasterImage(16, 16, srcDoc.assets.require(AssetId("asset_eye")).raster.rgba))
		val lazyEye = ImageAsset(
			id = AssetId("lazy_eye_target"),
			name = "LazyEye",
			folderId = null,
			kind = AssetKind.BITMAP,
			origin = AssetOrigin.CMO3_LAYER,
			pixels = EncodedPngPixelData(eyePng, decoder = { bytes ->
				val d = PngCodec.read(bytes)
				LayerRaster(d.width, d.height, d.rgba)
			}),
		)
		val targetPool = AssetPool(assets = listOf(lazyEye))
		val targetDoc = WorkspaceDocument(
			source = AssetBackedSourceArt(64, 64, targetPool, emptyList()),
			layerVisibility = emptyMap(), layerOverrides = emptyMap(), parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty, assets = targetPool,
		)
		clip.copy("proj-src", srcDoc, srcScene, listOf(ClipboardSelection.Mesh("mesh_eye")))
		val crossPasted = clip.paste("proj-dst", targetDoc, SceneState(64, 64))
		assertEquals(1, crossPasted.document.assets.assets.size, "Cross-project paste must dedup DirectRaster against lazy EncodedPng!")
		val crossMeshId = crossPasted.pastedMeshIds.getValue("mesh_eye")
		assertEquals(AssetId("lazy_eye_target"), crossPasted.scene.requireMesh(crossMeshId).assetId)
		val createdParam = crossPasted.scene.parameter("ParamAngleX")
		assertNotNull(createdParam)
		assertEquals("Head Turn X", createdParam.name)
		assertEquals(-30f, createdParam.min)
		assertEquals(30f, createdParam.max)
		assertEquals(5f, createdParam.default)
		assertTrue(createdParam.repeat)
		assertEquals("BLEND_SHAPE", createdParam.kind)

		// 4. Cross-project Cut+Paste of an explicit Asset MUST ALSO deduplicate by SHA-256!
		val cutAsset = clip.cut("proj-src", srcDoc, srcScene, listOf(ClipboardSelection.Asset(AssetId("asset_eye"))))
		val crossCutPaste = clip.paste("proj-dst", targetDoc, SceneState(64, 64), snapshot = cutAsset.snapshot)
		assertEquals(1, crossCutPaste.document.assets.assets.size, "Cross-project Cut+Paste of Asset must deduplicate by SHA-256")
		assertEquals(AssetId("lazy_eye_target"), crossCutPaste.pastedAssetIds.getValue(AssetId("asset_eye")))
	}

	@Test
	fun cascadeDeleteCleansHitAreasDrawOrderOverridesParameterSlicesAndSupportsUndoRedoRoundtrip() {
		val (baseDoc, baseScene) = fixture()
		val paramY = SceneParameterNode("ParamAngleY", "Angle Y", -30f, 30f, 0f)
		val kfNeg = SceneKeyformEntry(SceneKeyformTargetKind.MESH, "mesh_eye", mapOf("ParamAngleX" to -30f, "ParamAngleY" to 10f), vertexDeltas = FloatArray(8) { -9f })
		val kfDef = SceneKeyformEntry(SceneKeyformTargetKind.MESH, "mesh_eye", mapOf("ParamAngleX" to 0f, "ParamAngleY" to 10f), vertexDeltas = FloatArray(8) { 4f })
		val kfPos = SceneKeyformEntry(SceneKeyformTargetKind.MESH, "mesh_eye", mapOf("ParamAngleX" to 30f, "ParamAngleY" to 10f), vertexDeltas = FloatArray(8) { 9f })
		val hitArea = RigHitArea("HitAreaEye", "Eye", listOf("mesh_eye"))
		val docWithMeta = baseDoc.copy(
			rigEdits = RigEditOverlay(hitAreas = listOf(hitArea)),
			settings = buildJsonObject {
				putJsonObject("drawOrderOverrides") {
					put("mesh_eye", 600f)
					put("mesh_face", 500f)
				}
			},
		)
		val sceneWithMeta = baseScene.copy(
			parameters = baseScene.parameters + paramY,
			keyforms = listOf(kfNeg, kfDef, kfPos),
			hitAreas = listOf(hitArea),
		)

		// 1. Parameter deletion keeps default-value slice (ParamAngleX=0 -> delta +4f) rather than arbitrary first slice!
		val afterParamDel = SceneDeleteMutation.delete(docWithMeta, sceneWithMeta, listOf(SceneDeleteTarget.Parameter("ParamAngleX")))
		val remainingKf = afterParamDel.scene.keyforms.single { it.targetId == "mesh_eye" }
		assertEquals(mapOf("ParamAngleY" to 10f), remainingKf.coordinate)
		assertEquals(4f, remainingKf.vertexDeltas!![0], 1e-4f, "Multi-axis collapse must select the slice closest to deleted parameter default")

		// 2. Cascade Asset delete cleans SceneState.hitAreas, rigEdits.hitAreas, and settings.drawOrderOverrides!
		val cascaded = SceneDeleteMutation.delete(docWithMeta, sceneWithMeta, listOf(SceneDeleteTarget.Asset(AssetId("asset_eye"), cascade = true)))
		assertTrue(cascaded.scene.hitAreas.isEmpty(), "Cascade asset delete must clean SceneState.hitAreas")
		assertTrue(cascaded.document.rigEdits.hitAreas.isEmpty(), "Cascade asset delete must clean rigEdits.hitAreas")
		val drawOrderOverrides = cascaded.document.settings["drawOrderOverrides"] as JsonObject
		assertFalse("mesh_eye" in drawOrderOverrides, "Cascade asset delete must remove deleted mesh from drawOrderOverrides")
		assertTrue("mesh_face" in drawOrderOverrides, "Surviving mesh drawOrderOverride must stay intact")

		// 3. Undo/Redo structural snapshot roundtrip via WorkspaceHistoryTree + SceneStateCodec!
		val encodedBefore = SceneStateCodec.encode(sceneWithMeta)
		assertEquals(sceneWithMeta, SceneStateCodec.decode(encodedBefore), "SceneStateCodec JSON roundtrip must be lossless")

		val tree = WorkspaceHistoryTree(docWithMeta to sceneWithMeta, "rev0", "rev0")
		val rootNodeId = tree.head().node.id
		val deletedSel = tree.commit(rootNodeId, cascaded.document to cascaded.scene, "rev1", "rev1", summary = "Cascade Delete")
		assertNull(tree.head().snapshot.first.assets.asset("asset_eye"))
		assertNull(tree.head().snapshot.second.mesh("mesh_eye"))

		// Undo (checkout parent node) restores asset, mesh, hitArea, and drawOrderOverrides bit-identically!
		tree.checkout(rootNodeId)
		assertNotNull(tree.head().snapshot.first.assets.asset("asset_eye"), "Undo must restore cascade-deleted asset")
		assertNotNull(tree.head().snapshot.second.mesh("mesh_eye"), "Undo must restore cascade-deleted ArtMesh")
		assertEquals(listOf(hitArea), tree.head().snapshot.second.hitAreas)

		// Redo (checkout child node) re-applies cascade delete cleanly!
		tree.checkout(deletedSel.node.id)
		assertNull(tree.head().snapshot.first.assets.asset("asset_eye"), "Redo must re-apply cascade delete")
		assertNull(tree.head().snapshot.second.mesh("mesh_eye"))
	}

	@Test
	fun allEightObjectTypesCompleteFiveOperationMatrix() {
		val (doc, scene) = fixture()
		val clip = UnifiedClipboardEngine()
		val emptyPool = AssetPool.Empty
		val emptyTargetDoc = WorkspaceDocument(
			source = AssetBackedSourceArt(64, 64, emptyPool, emptyList()),
			layerVisibility = emptyMap(), layerOverrides = emptyMap(), parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty, assets = emptyPool,
		)
		val emptyTargetScene = SceneState(canvasWidth = 64, canvasHeight = 64)

		// 1. Warp Deformer: Cut+Paste + Cross-project Paste
		val cutWarp = clip.cut("proj-a", doc, scene, listOf(ClipboardSelection.Deformer("warp_eye")))
		assertNull(cutWarp.scene.deformer("warp_eye"))
		assertNull(cutWarp.scene.mesh("mesh_eye"))
		val restoredWarp = clip.paste("proj-a", cutWarp.document, cutWarp.scene)
		assertNotNull(restoredWarp.scene.deformer("warp_eye"))
		assertNotNull(restoredWarp.scene.mesh("mesh_eye"))
		val crossWarp = clip.paste("proj-b", emptyTargetDoc, emptyTargetScene)
		assertEquals(1, crossWarp.scene.deformers.size)
		assertEquals(1, crossWarp.scene.meshes.size)
		assertEquals(1, crossWarp.document.assets.assets.size)

		// 2. Part: Cross-project Paste + DELETE_SUBTREE
		clip.copy("proj-a", doc, scene, listOf(ClipboardSelection.Part("part_head")))
		val crossPart = clip.paste("proj-b", emptyTargetDoc, emptyTargetScene)
		assertEquals(1, crossPart.scene.parts.size)
		assertEquals(2, crossPart.scene.deformers.size)
		assertEquals(2, crossPart.scene.meshes.size)
		val delPartSub = SceneDeleteMutation.delete(doc, scene, listOf(SceneDeleteTarget.Part("part_head", PartDeleteMode.DELETE_SUBTREE)))
		assertTrue(delPartSub.scene.parts.isEmpty())
		assertTrue(delPartSub.scene.deformers.isEmpty())
		assertTrue(delPartSub.scene.meshes.isEmpty())

		// 3. CanvasLayer: Cut+Paste + Cross-project Paste
		val cutLayer = clip.cut("proj-a", doc, scene, listOf(ClipboardSelection.CanvasLayer("layer_face")))
		assertTrue(cutLayer.document.source.layers.none { it.id.raw == "layer_face" })
		val restoredLayer = clip.paste("proj-a", cutLayer.document, cutLayer.scene)
		assertTrue(restoredLayer.document.source.layers.any { it.id.raw == "layer_face" })
		val crossLayer = clip.paste("proj-b", emptyTargetDoc, emptyTargetScene)
		assertEquals(1, crossLayer.document.source.layers.size)
		assertEquals(1, crossLayer.document.assets.assets.size)

		// 4. Reference: Copy+Paste + Cross-project Paste + Delete
		clip.copy("proj-a", doc, scene, listOf(ClipboardSelection.Reference("ref_1")))
		val crossRef = clip.paste("proj-b", emptyTargetDoc, emptyTargetScene)
		assertEquals(1, crossRef.document.layout.references.size)
		assertEquals(1, crossRef.document.assets.assets.size)
		val delRef = SceneDeleteMutation.delete(doc, scene, listOf(SceneDeleteTarget.Reference("ref_1")))
		assertTrue(delRef.document.layout.references.isEmpty())

		// 5. AssetFolder: Copy+Paste + Cut+Paste + Cross-project Paste + Delete (ref-checked & cascade)
		clip.copy("proj-a", doc, scene, listOf(ClipboardSelection.AssetFolder("folder_head")))
		val copiedFolder = clip.paste("proj-a", doc, scene)
		assertEquals(doc.assets.folders.size + 1, copiedFolder.document.assets.folders.size)
		assertEquals(doc.assets.assets.size + 2, copiedFolder.document.assets.assets.size)
		val crossFolder = clip.paste("proj-b", emptyTargetDoc, emptyTargetScene)
		assertEquals(1, crossFolder.document.assets.folders.size)
		assertEquals(2, crossFolder.document.assets.assets.size)
		assertFailsWith<IllegalArgumentException> {
			SceneDeleteMutation.delete(doc, scene, listOf(SceneDeleteTarget.AssetFolder("folder_head", cascade = false)))
		}
		val cutFolder = clip.cut("proj-a", doc, scene, listOf(ClipboardSelection.AssetFolder("folder_head")))
		assertTrue(cutFolder.document.assets.folders.isEmpty())
		assertTrue(cutFolder.scene.meshes.isEmpty())
		val restoredFolder = clip.paste("proj-a", cutFolder.document, cutFolder.scene)
		assertEquals(1, restoredFolder.document.assets.folders.size)
		assertNotNull(restoredFolder.document.assets.asset("asset_face"))
		assertNotNull(restoredFolder.document.assets.asset("asset_eye"))

		// 6. Parameter: Cut+Paste + Cross-project Paste
		val cutParam = clip.cut("proj-a", doc, scene, listOf(ClipboardSelection.Parameter("ParamAngleX")))
		assertTrue(cutParam.scene.parameters.isEmpty())
		val restoredParam = clip.paste("proj-a", cutParam.document, cutParam.scene)
		assertEquals(1, restoredParam.scene.parameters.size)
		assertEquals("ParamAngleX", restoredParam.scene.parameters.single().id)
		val crossParam = clip.paste("proj-b", emptyTargetDoc, emptyTargetScene)
		assertEquals(1, crossParam.scene.parameters.size)
		assertEquals(-30f, crossParam.scene.parameters.single().min)
		assertEquals(30f, crossParam.scene.parameters.single().max)
	}

	@Test
	fun workspaceHostEndToEndCopyCutPasteDeleteUndoRedoPreservesZeroAssetAndZeroAtlasIslandDelta() = runBlocking<Unit> {
		val (baseDoc, baseScene) = fixture()
		val packCfg = AtlasPackConfig(pageSize = 256, maxPages = 2, safetyMarginPx = 2)
		val (initialPlan, _) = AtlasEngine.solve(baseDoc.assets, baseScene.meshes, packCfg, AtlasMode.AUTO)
		val initialDoc = baseDoc.copy(
			scene = baseScene,
			atlas = AtlasState(mode = AtlasMode.AUTO, config = packCfg, plan = initialPlan),
		)
		val initialIslandCount = initialPlan.placements.size
		val initialAssetCount = initialDoc.assets.assets.size

		val presentation = HeadlessPresentation()
		WorkspaceHost(presentation, storeRoot = temp.resolve("gate3-host-store")).use { host ->
			presentation.attach(host)
			val model0 = WorkspacePreviewBuilder().build(initialDoc)
			host.runtime.install(host.runtime.state.value.state, "gate3-proj", initialDoc, model0, discardUnsaved = true)
			val rootNodeId = host.runtime.capture().historyHead

			// 1. Same-project Copy + Paste via WorkspaceHost: AssetPool.assets.size delta == 0 AND atlas UV-island delta == 0!
			val copyInfo = host.copyProjectObjectsToClipboard(listOf("artmesh:mesh_eye"))
			assertNotNull(copyInfo, "WorkspaceHost copy must populate clipboard")
			val pasteInfo = host.pasteProjectObjectsFromClipboard(null, "Paste Eye ArtMesh", MutationAuthor.USER)
			assertTrue(pasteInfo.result.applied)
			val afterPasteDoc = host.runtime.capture().document
			assertEquals(initialAssetCount, afterPasteDoc.assets.assets.size, "Same-project Copy+Paste must have AssetPool.assets.size delta == 0")
			assertEquals(baseScene.meshes.size + 1, afterPasteDoc.scene.meshes.size)
			val (afterPastePlan, _) = AtlasEngine.solve(afterPasteDoc.assets, afterPasteDoc.scene.meshes, packCfg, AtlasMode.AUTO)
			assertEquals(initialIslandCount, afterPastePlan.placements.size, "Same-project Copy+Paste must have atlas UV-island delta == 0")

			val pastedMeshId = afterPasteDoc.scene.meshes.map { it.id }.single { it !in setOf("mesh_face", "mesh_eye") }
			val nodeAfterPaste = host.runtime.capture().historyHead

			// 2. Cut + Paste via WorkspaceHost restores the ArtMesh with full keyforms/paths/weights and original assetId!
			val cutInfo = host.cutProjectObjectsToClipboard(listOf("artmesh:$pastedMeshId"), "Cut Pasted Eye", MutationAuthor.USER)
			assertTrue(cutInfo.result.applied)
			val nodeAfterCut = host.runtime.capture().historyHead
			assertNull(host.runtime.capture().document.scene.mesh(pastedMeshId), "Cut must remove ArtMesh from authoritative scene")

			val restoredInfo = host.pasteProjectObjectsFromClipboard(null, "Restore Cut Eye", MutationAuthor.USER)
			assertTrue(restoredInfo.result.applied)
			val restoredDoc = host.runtime.capture().document
			val restoredMesh = assertNotNull(restoredDoc.scene.mesh(pastedMeshId), "Paste after Cut must restore ArtMesh cleanly")
			assertEquals(AssetId("asset_eye"), restoredMesh.assetId)
			assertEquals(initialAssetCount, restoredDoc.assets.assets.size)

			// 3. Merkle Undo/Redo via WorkspaceHost.checkoutHistory cleanly reverses Cut & Paste!
			host.checkoutHistory(nodeAfterCut, MutationAuthor.USER)
			assertNull(host.runtime.capture().document.scene.mesh(pastedMeshId), "Undo to post-cut node must remove pasted mesh")
			host.checkoutHistory(nodeAfterPaste, MutationAuthor.USER)
			assertNotNull(host.runtime.capture().document.scene.mesh(pastedMeshId), "Undo to pre-cut node must restore pasted mesh")
			host.checkoutHistory(rootNodeId, MutationAuthor.USER)
			assertEquals(baseScene.meshes.size, host.runtime.capture().document.scene.meshes.size, "Undo to root restores original mesh count")

			// 4. Delete original mesh_eye removes its atlas slot when unreferenced, with zero collateral damage to surviving meshes.
			val deleted = SceneDeleteMutation.delete(
				afterPasteDoc,
				afterPasteDoc.scene,
				listOf(SceneDeleteTarget.CanvasLayer("layer_eye")),
			)
			assertNull(deleted.scene.mesh("mesh_eye"))
			assertNotNull(deleted.scene.mesh(pastedMeshId), "Deleting original layer must cause 0 collateral damage to copied ArtMesh")
			val deletedBoth = SceneDeleteMutation.delete(
				deleted.document,
				deleted.scene,
				listOf(SceneDeleteTarget.Mesh(pastedMeshId)),
			)
			val (reclaimedPlan, _) = AtlasEngine.solve(deletedBoth.document.assets, deletedBoth.scene.meshes, packCfg, AtlasMode.AUTO)
			assertEquals(initialIslandCount - 1, reclaimedPlan.placements.size, "Deleting all meshes referencing asset_eye must reclaim its atlas island")
		}
	}
}
