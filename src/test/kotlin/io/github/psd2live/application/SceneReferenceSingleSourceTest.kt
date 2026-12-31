package io.github.psd2live.application

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.application.asset.AssetReferenceGraph
import io.github.psd2live.application.clipboard.ClipboardSelection
import io.github.psd2live.application.clipboard.UnifiedClipboardCodec
import io.github.psd2live.application.clipboard.UnifiedClipboardEngine
import io.github.psd2live.application.scene.SceneDeleteMutation
import io.github.psd2live.application.scene.SceneDeleteTarget
import io.github.psd2live.core.paint.AssetPaintDab
import io.github.psd2live.document.CanvasViewport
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
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.SceneReferenceNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.LegacyMigrationPolicy
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.V3ArchiveSession
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceLayout
import io.github.psd2live.project.WorkspaceLayoutCodec
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.scenario.Characters
import io.github.psd2live.ui.TransformHandles
import io.github.psd2live.ui.views.ReferenceCanvasInteraction
import io.github.psd2live.ui.views.pickCanvasReference
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Focused Single Source of Truth verification for P1-4:
 * Every reference image lifecycle (v3 persistence, paint canvas-expansion UV/rect sync, copy/cut/paste,
 * true delete, locked click-through, and undo/redo) operates strictly on `SceneState.references`.
 */
class SceneReferenceSingleSourceTest {
	@TempDir
	lateinit var temp: Path

	private fun solidRaster(w: Int, h: Int, r: Int, g: Int, b: Int): LayerRaster {
		val rgba = ByteArray(w * h * 4)
		for (i in 0 until w * h) {
			rgba[i * 4] = r.toByte()
			rgba[i * 4 + 1] = g.toByte()
			rgba[i * 4 + 2] = b.toByte()
			rgba[i * 4 + 3] = 255.toByte()
		}
		return LayerRaster(w, h, rgba)
	}

	@Test
	fun ssotPersistencePaintExpansionClipboardDeleteLockedClickThroughAndUndoRedo() = runBlocking {
		val aid = AssetId("asset_shared")
		val asset = ImageAsset(
			id = aid,
			name = "SharedRefArt",
			folderId = null,
			kind = AssetKind.BITMAP,
			origin = AssetOrigin.USER_IMPORT,
			pixels = DirectRasterPixelData(solidRaster(16, 16, 40, 140, 220)),
		)
		val pool = AssetPool(emptyList(), listOf(asset))
		val rec = SceneLayerRecord(LayerId("layer_shared"), aid, "Shared", order = 0, bounds = LayerBounds(20, 20, 16, 16))
		val source = AssetBackedSourceArt(128, 128, pool, listOf(rec))
		val mesh = ArtMeshNode(
			id = "mesh_shared",
			name = "SharedMesh",
			assetId = aid,
			layerId = "layer_shared",
			restPositions = floatArrayOf(20f, 20f, 36f, 20f, 36f, 36f, 20f, 36f),
			assetUvs = floatArrayOf(0f, 0f, 16f, 0f, 16f, 16f, 0f, 16f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val straightRef = SceneReferenceNode(
			id = "ref_straight",
			assetId = aid,
			rect = LayerCanvasRect(40f, 50f, 32f, 32f),
			opacity = 0.75f,
			visible = true,
			rotation = 0f,
			locked = false,
			under = false,
			pins = listOf(mapOf("ParamAngleX" to 10f)),
		)
		val rotatedLockedRef = SceneReferenceNode(
			id = "ref_rot_locked",
			assetId = aid,
			rect = LayerCanvasRect(40f, 50f, 32f, 32f),
			opacity = 0.4f,
			visible = true,
			rotation = 90f,
			locked = true,
			under = false,
		)
		val scene = SceneState(
			canvasWidth = 128,
			canvasHeight = 128,
			meshes = listOf(mesh),
			layers = listOf(rec),
			references = listOf(straightRef, rotatedLockedRef),
		)
		val doc = WorkspaceDocument(
			source = source,
			layerVisibility = mapOf("layer_shared" to true),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty,
			layout = WorkspaceLayout.Empty,
			assets = pool,
			scene = scene,
		)

		// 1. SSOT v3 archive persistence: scene.references round-trips verbatim and layout JSON has ZERO reference keys.
		val archive = temp.resolve("ssot-refs.psd2live")
		val store = WorkspaceStore(temp.resolve("store-persist"))
		val rev = WorkspaceRevisions.of(doc)
		val history = WorkspaceHistoryTree(doc, rev, rev)
		val repo = ProjectRepository(writeHeadCache = false)
		repo.save(
			ProjectSaveCapture(
				projectId = "ssot-refs",
				history = history.state(),
				presentation = JsonObject(emptyMap()),
				originalSource = null,
				store = store,
				persistFullHistory = true,
			),
			archive,
		)
		V3ArchiveSession.open(archive).use { session ->
			val rawHead = session.readSnapshotByTreeHash(session.commits.last().treeHash)
			val rawLayout = rawHead[WorkspaceLayoutCodec.LAYOUT] as? JsonObject
			assertNull(rawLayout?.get("reference"), "Clean v3 archive must never write layout.reference")
			assertNull(rawLayout?.get("references"), "Clean v3 archive must never write layout.references")
		}
		repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val reloaded = opened.history.head().snapshot
			assertEquals(listOf(straightRef, rotatedLockedRef), reloaded.scene.references)
			assertEquals(3, AssetReferenceGraph.build(reloaded).refCount(aid))
		}

		// 2. Paint canvas-expansion updates ArtMesh assetUvs AND both straight + rotated SceneReferenceNode rects via SSOT.
		val painted = WorkspaceMaterialPixels.paintDabs(
			document = doc,
			assetId = aid,
			dabs = listOf(AssetPaintDab(centerX = -3f, centerY = -2f, radius = 1f, r = 255, g = 0, b = 255, a = 255)),
			targetLayerId = "layer_shared",
			targetMeshId = "mesh_shared",
		)
		val expandedAsset = painted.assets.require(aid)
		assertTrue(expandedAsset.width > 16 && expandedAsset.height > 16, "Negative-coord dab must expand asset")
		val padLeft = expandedAsset.width - 16
		val padTop = expandedAsset.height - 16
		val paintedMesh = painted.scene.requireMesh("mesh_shared")
		assertEquals(padLeft.toFloat(), paintedMesh.assetUvs[0], 1e-3f, "ArtMesh assetUvs.u must shift by +padLeft")
		assertEquals(padTop.toFloat(), paintedMesh.assetUvs[1], 1e-3f, "ArtMesh assetUvs.v must shift by +padTop")
		val shiftedStraight = assertNotNull(painted.scene.reference("ref_straight"))
		assertEquals(40f - padLeft * 2f, shiftedStraight.rect.left, 1e-3f, "Straight SceneReferenceNode left must shift by -padLeft*scaleX")
		assertEquals(50f - padTop * 2f, shiftedStraight.rect.top, 1e-3f, "Straight SceneReferenceNode top must shift by -padTop*scaleY")
		assertEquals(expandedAsset.width * 2f, shiftedStraight.rect.width, 1e-3f)
		assertEquals(expandedAsset.height * 2f, shiftedStraight.rect.height, 1e-3f)
		val shiftedRot = assertNotNull(painted.scene.reference("ref_rot_locked"))
		assertEquals(expandedAsset.width * 2f, shiftedRot.rect.width, 1e-3f)
		assertEquals(expandedAsset.height * 2f, shiftedRot.rect.height, 1e-3f)
		// For a 90deg clockwise rotation, center shift is (+padTop*sy/2, -padLeft*sx/2) -> verify center moved accurately!
		val expectedRotCx = (40f + 16f) + (padTop * 2f * 0.5f)
		val expectedRotCy = (50f + 16f) - (padLeft * 2f * 0.5f)
		assertEquals(expectedRotCx, shiftedRot.rect.left + shiftedRot.rect.width * 0.5f, 1e-3f)
		assertEquals(expectedRotCy, shiftedRot.rect.top + shiftedRot.rect.height * 0.5f, 1e-3f)

		// 3. Locked click-through: locked top reference passes through to unlocked reference beneath it and refuses handles.
		val view = CanvasViewport(1.0, 0.0, 0.0, 256f, 256f)
		val center = Offset(56f, 66f)
		val picked = pickCanvasReference(doc.scene.references, center, view) { true }
		assertEquals("ref_straight", picked?.id, "Locked top SceneReferenceNode must click-through to unlocked SceneReferenceNode")
		val interaction = ReferenceCanvasInteraction()
		assertFalse(interaction.press(rotatedLockedRef, view, center, TransformHandles.ALL))
		assertTrue(interaction.press(straightRef, view, center, TransformHandles.ALL))

		// 4. Copy / Cut / Paste (including UnifiedClipboardCodec round-trip) + True Delete using scene.references alone.
		val clip = UnifiedClipboardEngine()
		val copiedSnap = clip.copy("proj-a", doc, doc.scene, listOf(ClipboardSelection.Reference("ref_straight")))
		val (manifest, rasters) = UnifiedClipboardCodec.encode(copiedSnap)
		val decodedSnap = assertNotNull(UnifiedClipboardCodec.decode(manifest, rasters))
		assertEquals(listOf(straightRef), decodedSnap.references)

		val pastedSame = clip.paste("proj-a", doc, doc.scene, decodedSnap)
		assertEquals(3, pastedSame.scene.references.size)
		assertEquals(3, pastedSame.document.scene.references.size)
		assertEquals(1, pastedSame.document.assets.assets.size, "Same-project reference paste must share AssetId")

		val cut = clip.cut("proj-a", doc, doc.scene, listOf(ClipboardSelection.Reference("ref_straight")))
		assertEquals(listOf("ref_rot_locked"), cut.scene.references.map { it.id })
		assertEquals(listOf("ref_rot_locked"), cut.document.scene.references.map { it.id })
		val restored = clip.paste("proj-a", cut.document, cut.scene)
		assertEquals(setOf("ref_rot_locked", "ref_straight"), restored.scene.references.mapTo(HashSet()) { it.id })

		val deleted = SceneDeleteMutation.delete(doc, doc.scene, listOf(SceneDeleteTarget.Reference("ref_rot_locked")))
		assertEquals(listOf("ref_straight"), deleted.scene.references.map { it.id })
		assertEquals(listOf("ref_straight"), deleted.document.scene.references.map { it.id })

		// 5. Undo / Redo end-to-end via WorkspaceHost using scene.references alone (zero layout.references).
		HeadlessPresentation().use { presentation ->
			WorkspaceHost(presentation, temp.resolve("host-undo")).use { host ->
				presentation.attach(host)
				host.createLayoutProject(64, 64, discardUnsaved = true)
				val disc = Characters.disc(Files.createDirectories(temp.resolve("disc")), size = 12)
				host.applyDocumentEdits(
					requireNotNull(host.stateToken()),
					"Import disc",
					listOf(WorkspaceDocumentOperation(WorkspaceMaterialEdits.ADD, buildJsonObject {
						putJsonArray("paths") { add(kotlinx.serialization.json.JsonPrimitive(disc.toAbsolutePath().toString())) }
					})),
					MutationAuthor.USER,
				)
				val matId = assertNotNull(host.layoutState()).assets.userAssets().single().id.raw
				val beforeAdd = host.history().headNodeId
				host.applyDocumentEdits(
					requireNotNull(host.stateToken()),
					"Add reference",
					listOf(WorkspaceDocumentOperation(WorkspaceMaterialEdits.ADD_REFERENCE, buildJsonObject {
						put("material_id", matId)
						put("opacity", 0.6f)
						put("under", true)
					})),
					MutationAuthor.USER,
				)
				val afterAdd = host.history().headNodeId
				assertEquals(1, assertNotNull(host.layoutState()).references.size)
				assertEquals(0.6f, assertNotNull(host.layoutState()).references.single().opacity, 1e-4f)
				assertTrue(assertNotNull(host.layoutState()).references.single().under)

				host.checkoutHistory(beforeAdd, MutationAuthor.USER)
				assertTrue(assertNotNull(host.layoutState()).references.isEmpty(), "Undo must clear scene.references")

				host.checkoutHistory(afterAdd, MutationAuthor.USER)
				assertEquals(1, assertNotNull(host.layoutState()).references.size, "Redo must restore scene.references")
				assertEquals(matId, assertNotNull(host.layoutState()).references.single().assetId.raw)
			}
		}
	}
}
