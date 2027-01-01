/**
 * End-to-end tests for SSOT base mesh solidification, v3 archive round-trips,
 * and explicit per-layer mesh override refreshes.
 */
package io.github.psd2live.project

import io.github.psd2live.application.*
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.*
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.test.*

/** End-to-end tests for SSOT base mesh solidification (`WorkspaceDocument.scene`), v3 archive round-trips, and explicit mesh refresh. */
class BaseMeshSolidificationTest {
    companion object {
        private val preparedHead: Pair<WorkspaceDocument, RigPreviewModel> by lazy {
            val artwork = Characters.head(physics = false).withIngestedAssets()
            val source = artwork.copy(rigEdits = RigEditOverlay(modifierStack = RigModifierStack().toJson()))
            val choices = WorkspaceInitialPreset(
                clothing = false,
                motionBasic = false,
                motionSkeleton = false,
                frontHair = WorkspaceInitialHair.OFF,
                backHair = WorkspaceInitialHair.OFF,
            )
            val (doc, preview) = WorkspacePresetInitialization.prepare(source, WorkspaceRasterWork.Direct, choices)
            val scene = SceneStateMapper.fromRig(preview.rig, doc.source, doc.assets, preview.atlas)
            doc.withScene(scene).copy(rigEdits = doc.rigEdits.copy(modifierStack = RigModifierStack().toJson())) to preview
        }
    }

    @Test
    fun solidifiedScenePreservesExactVertexCountsAcrossAlteredDefaultMeshSpacing() = runBlocking {
        val (doc, preview) = preparedHead

        val opaqueLayerIds = doc.source.layers.filter { layer ->
            preview.analysis.layers.firstOrNull { it.source.id == layer.id }?.opaquePixels ?: 0 > 0
        }.map { it.id.raw }.toSet()
        assertTrue(opaqueLayerIds.isNotEmpty())
        val sceneLayerIds = doc.scene.meshes.mapNotNull { it.layerId }.toSet()
        assertTrue(sceneLayerIds.containsAll(opaqueLayerIds), "Every opaque source layer must be solidified in SceneState")

        // Rebuilding via WorkspacePreviewBuilder with drastically altered default meshSpacing must preserve exact solidified vertex counts!
        val baseCounts = doc.scene.meshes.associate { it.id to it.vertexCount }
        val alteredConfig = doc.config().copy(meshSpacing = 60, meshMaxEdgeDistance = 64f, meshInteriorDensity = 128f)
        val alteredDoc = doc.copy(settings = WorkspaceSettingsCodec.encode(alteredConfig))
        val rebuilt = WorkspacePreviewBuilder().build(alteredDoc)
        val rebuiltCounts = rebuilt.rig.puppet.drawables.associate { it.id.raw to it.mesh!!.vertexCount }
        assertEquals(baseCounts, rebuiltCounts, "Opening/rebuilding with solidified SceneState must never drift vertex counts")
    }

    @Test
    fun solidifiedSceneRoundTripsLosslesslyThroughV3ArchiveAndMerkleTree() = runBlocking {
        val (doc, _) = preparedHead
        assertTrue(doc.scene.meshes.isNotEmpty())

        val tempDir = Files.createTempDirectory("psd2live-scene-solid-test")
        try {
            // 1. Real WorkspaceStore + ProjectRepository save/reopen under strict REQUIRE_EXPLICIT_CONVERSION.
            val archive = tempDir.resolve("solidified.psd2live")
            val store = WorkspaceStore(tempDir.resolve("working"))
            val projectId = "proj-scene-solid"
            val revision = WorkspaceRevisions.of(doc)
            val tree = io.github.psd2live.history.WorkspaceHistoryTree(doc, revision, revision)
            store.persistHistory(projectId, tree.state())
            val repo = ProjectRepository(writeHeadCache = false)
            repo.save(
                ProjectSaveCapture(
                    projectId = projectId,
                    history = tree.state(),
                    presentation = JsonObject(emptyMap()),
                    originalSource = null,
                    store = store,
                ),
                archive,
            )
            repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
                val reopenedDoc = opened.history.head().snapshot
                assertEquals(doc.scene.meshes.size, reopenedDoc.scene.meshes.size)
                for ((before, after) in doc.scene.meshes.zip(reopenedDoc.scene.meshes)) {
                    assertEquals(before.id, after.id)
                    assertContentEquals(before.restPositions, after.restPositions)
                    assertContentEquals(before.assetUvs, after.assetUvs)
                    assertContentEquals(before.indices, after.indices)
                }
                assertEquals(WorkspaceRevisions.of(doc), WorkspaceRevisions.of(reopenedDoc))
            }

            // 2. MerkleTreeV3: write solidified scene and verify lossless read + zero scene duplication across unrelated edits.
            val projectRoot = store.projectRoot(projectId)
            val snapshot1 = store.encodeDocumentForV3(doc, projectRoot)
            val editedDoc = doc.copy(settings = JsonObject(doc.settings + ("note" to JsonPrimitive("unchanged-scene"))))
            val snapshot2 = store.encodeDocumentForV3(editedDoc, projectRoot)
            val v3Store = InMemoryV3ObjectStore()
            val w1 = MerkleTreeV3.writeSnapshot(snapshot1, v3Store, commitOrder = 0)
            val w2 = MerkleTreeV3.writeSnapshot(snapshot2, v3Store, commitOrder = 1)
            assertEquals(snapshot1, MerkleTreeV3.readSnapshot(w1.rootTreeHash, v3Store))
            assertEquals(snapshot2, MerkleTreeV3.readSnapshot(w2.rootTreeHash, v3Store))
            val diff = MerkleTreeV3.diffTrees(w1.rootTreeHash, w2.rootTreeHash, v3Store)
            assertEquals(listOf("settings"), diff.modifiedPaths, "Unrelated setting edit must share the entire scene subtree")
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun explicitLayerMeshUpdateRefreshesOnlyAffectedLayerOverrideAndRebuildsMesh() = runBlocking {
        val (doc, preview) = preparedHead
        val targetLayerId = "face"
        val originalFaceVertices = assertNotNull(
            preview.rig.puppet.drawables.firstOrNull { preview.rig.layerIdByDrawableId[it.id.raw] == targetLayerId }?.mesh?.vertexCount
        )

        val edited = WorkspaceDocumentEdits.mesh(
            doc,
            preview,
            targetLayerId,
            buildJsonObject {
                put("maxEdgeDistance", 48f)
                put("interiorDensity", 96f)
            },
            reset = false,
        )
        assertNotNull(edited.meshOverrides[targetLayerId], "Explicit layer_mesh_update must record override for target layer")
        assertEquals(setOf(targetLayerId), edited.meshOverrides.keys, "Unrelated layers must not receive mesh overrides")

        val rebuilt = PSD2LivePipeline().buildPreview(edited.source, edited.config().copy(rigEdits = RigEditOverlay.Empty))
        val refreshedFaceVertices = assertNotNull(
            rebuilt.rig.puppet.drawables.firstOrNull { rebuilt.rig.layerIdByDrawableId[it.id.raw] == targetLayerId }?.mesh?.vertexCount
        )
        assertNotEquals(originalFaceVertices, refreshedFaceVertices, "Rebuilt face mesh should reflect updated mesh settings")
    }
}
