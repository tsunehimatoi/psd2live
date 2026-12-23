package io.github.psd2live.project

import io.github.psd2live.application.*
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.document.*
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.test.*

/** End-to-end tests for base mesh solidification (`RigEditOverlay.meshSeeds`), archive round-trips, and explicit mesh refresh. */
class BaseMeshSolidificationTest {
    @Test
    fun presetInitializationSolidifiesMeshesWithoutPollutingAuthoringJournal() {
        val artwork = Characters.head(physics = false)
        val source = artwork.copy(rigEdits = RigEditOverlay(modifierStack = RigModifierStack().toJson()))
        val choices = WorkspaceInitialPreset(
            clothing = false,
            motionBasic = false,
            motionSkeleton = false,
            frontHair = WorkspaceInitialHair.OFF,
            backHair = WorkspaceInitialHair.OFF,
        )
        val (doc, preview) = WorkspacePresetInitialization.prepare(source, WorkspaceRasterWork.Direct, choices)

        assertTrue(doc.rigEdits.authoringJournal.isEmpty(), "Solidifying base meshes must not pollute authoringJournal")
        val opaqueLayerIds = doc.source.layers.filter { layer ->
            preview.analysis.layers.firstOrNull { it.source.id == layer.id }?.opaquePixels ?: 0 > 0
        }.map { it.id.raw }.toSet()
        assertTrue(opaqueLayerIds.isNotEmpty())
        assertEquals(opaqueLayerIds, doc.rigEdits.meshSeeds.keys, "Every opaque source layer must be solidified in meshSeeds")
        // Verify fixed_topology = false so skeleton refinement is not disabled on solidified base meshes.
        for ((layerId, seed) in doc.rigEdits.meshSeeds) {
            assertEquals(false, seed["fixed_topology"]?.jsonPrimitive?.booleanOrNull, "Layer $layerId seed should keep fixed_topology=false")
        }

        // Rebuilding with drastically altered default meshSpacing must still produce the exact solidified vertex counts!
        val baseCounts = preview.baseRig.puppet.drawables.associate { it.id.raw to it.mesh!!.vertexCount }
        val alteredSettings = doc.config().copy(meshSpacing = 60, meshMaxEdgeDistance = 64f, meshInteriorDensity = 128f)
        val rebuilt = PSD2LivePipeline().buildPreview(doc.source, alteredSettings)
        val rebuiltCounts = rebuilt.baseRig.puppet.drawables.associate { it.id.raw to it.mesh!!.vertexCount }
        assertEquals(baseCounts, rebuiltCounts, "Opening/rebuilding with solidified meshSeeds must never drift vertex counts")
    }

    @Test
    fun meshSeedsRoundTripLosslesslyThroughV2AndV3Archives() = runBlocking {
        val artwork = Characters.head(physics = false)
        val source = artwork.copy(rigEdits = RigEditOverlay(modifierStack = RigModifierStack().toJson()))
        val choices = WorkspaceInitialPreset(
            clothing = false,
            motionBasic = false,
            motionSkeleton = false,
            frontHair = WorkspaceInitialHair.OFF,
            backHair = WorkspaceInitialHair.OFF,
        )
        val (doc, _) = WorkspacePresetInitialization.prepare(source, WorkspaceRasterWork.Direct, choices)
        assertTrue(doc.rigEdits.meshSeeds.isNotEmpty())

        val tempDir = Files.createTempDirectory("psd2live-mesh-seeds-test")
        try {
            // 1. Real WorkspaceStore + ProjectRepository save/reopen (full end-to-end persistence).
            val archive = tempDir.resolve("solidified.psd2live")
            val store = WorkspaceStore(tempDir.resolve("working"))
            val projectId = "proj-mesh-seeds"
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
            repo.open(archive).use { opened ->
                val reopenedDoc = opened.history.head().snapshot
                assertEquals(doc.rigEdits.meshSeeds, reopenedDoc.rigEdits.meshSeeds)
                assertEquals(WorkspaceRevisions.of(doc), WorkspaceRevisions.of(reopenedDoc))
            }

            // 2. ProjectFormatV2: split into dedicated mesh-seeds node and verify lossless join + sharing across edits.
            val snapshot = buildJsonObject {
                putJsonObject("settings") { put("atlasSize", 256) }
                putJsonObject("rigEdits") {
                    putJsonArray("authoringJournal") {}
                    put("meshSeeds", JsonObject(doc.rigEdits.meshSeeds.toSortedMap()))
                }
            }
            val v2Root = tempDir.resolve("v2")
            val index1 = ProjectFormatV2.split(v2Root, snapshot)
            val meshSeedsHash1 = index1.getValue("nodes").jsonObject["mesh-seeds"]?.jsonPrimitive?.content
            assertNotNull(meshSeedsHash1, "ProjectFormatV2 must store meshSeeds in a dedicated content-addressed mesh-seeds node")
            val rejoined = ProjectFormatV2.join(v2Root, index1)
            assertEquals(snapshot, rejoined, "ProjectFormatV2 split/join must be 100% lossless with meshSeeds")

            // A subsequent authoring edit must reuse the exact same mesh-seeds node hash.
            val editedSnapshot = buildJsonObject {
                putJsonObject("settings") { put("atlasSize", 256) }
                putJsonObject("rigEdits") {
                    putJsonArray("authoringJournal") { addJsonObject { put("op", "test_noop") } }
                    put("meshSeeds", JsonObject(doc.rigEdits.meshSeeds.toSortedMap()))
                }
            }
            val index2 = ProjectFormatV2.split(v2Root, editedSnapshot)
            assertEquals(meshSeedsHash1, index2.getValue("nodes").jsonObject["mesh-seeds"]?.jsonPrimitive?.content)

            // 3. MerkleTreeV3: write per-layer meshSeeds tree and verify lossless read.
            val v3Store = InMemoryV3ObjectStore()
            val written = MerkleTreeV3.writeSnapshot(snapshot, v3Store)
            val readBack = MerkleTreeV3.readSnapshot(written.rootTreeHash, v3Store)
            assertEquals(snapshot, readBack, "MerkleTreeV3 write/read must be 100% lossless with meshSeeds")
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun explicitLayerMeshUpdateRefreshesOnlyAffectedLayerSeedAndPreservesOthers() = runBlocking {
        val artwork = Characters.head(physics = false)
        val source = artwork.copy(rigEdits = RigEditOverlay(modifierStack = RigModifierStack().toJson()))
        val choices = WorkspaceInitialPreset(
            clothing = false,
            motionBasic = false,
            motionSkeleton = false,
            frontHair = WorkspaceInitialHair.OFF,
            backHair = WorkspaceInitialHair.OFF,
        )
        val (doc, preview) = WorkspacePresetInitialization.prepare(source, WorkspaceRasterWork.Direct, choices)
        val targetLayerId = "face"
        val originalFaceSeed = assertNotNull(doc.rigEdits.meshSeeds[targetLayerId])
        val otherSeedsBefore = doc.rigEdits.meshSeeds - targetLayerId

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
        assertNull(edited.rigEdits.meshSeeds[targetLayerId], "Explicit layer_mesh_update must drop the affected layer's old seed")
        assertEquals(otherSeedsBefore, edited.rigEdits.meshSeeds, "Unrelated layers must retain their solidified seeds")

        val normalized = WorkspacePreviewBuilder().normalizeMeshEdits(edited, preview)
        val refreshedFaceSeed = assertNotNull(normalized.rigEdits.meshSeeds[targetLayerId], "normalizeMeshEdits must re-solidify the updated layer")
        assertNotEquals(originalFaceSeed, refreshedFaceSeed, "Re-solidified face seed should reflect the new mesh settings")
        assertEquals(otherSeedsBefore, normalized.rigEdits.meshSeeds - targetLayerId)
    }
}
