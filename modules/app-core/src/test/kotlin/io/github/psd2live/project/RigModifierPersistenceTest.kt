/**
 * Verifies modifier stack JSON round-tripping, revision hashing, derived raster
 * persistence across cold reopen, and per-instance Merkle tree splitting in v3.
 */
package io.github.psd2live.project

import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.*
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.SceneChildRef
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.format.model.Bytes
import io.github.psd2live.format.model.TileArt
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class RigModifierPersistenceTest {
    @TempDir lateinit var temp: Path

    private fun stack() = RigModifierStack()
        .add("motion", 1, listOf(ModifierTarget("mesh", "mesh")), presetGroup = "recommended")
        .withOverrides("m1", listOf(buildJsonObject { put("op", "structure"); putJsonArray("edits") {} }))
        .remove("m1")
        .add("physics", 1, listOf(ModifierTarget("part", "body")), buildJsonObject { put("input", "ParamX") },
            outputAliases = mapOf("physics" to "existing-physics"))
        .update("m2") { it.copy(enabled = false) }
        .add("motion", 1, listOf(ModifierTarget("mesh", "mesh")))
        .update("m3") { it.copy(enabled = false, inputFingerprint = "a".repeat(64),
            parameterProviders = mapOf("ParamX" to "m2"),
            config = buildJsonObject {
                put("number", 0.125); put("enabled", false); put("text", "custom")
                put("optional", JsonNull)
                putJsonArray("nested") { add(buildJsonObject { put("value", 7) }) }
            }) }
        .move("m3", 0)
        .let { it.copy(organization = RigModifierOrganization.nodes(it),
            initializationFailures = mapOf("m3" to "Preparation failed"), retryRevisions = mapOf("m3" to 4L)) }

    @Test fun pluginIdentityAndDependencyLocksSurviveJsonRoundTrip() {
        val original = stack().let { stack -> stack.copy(instances = stack.instances.map { instance ->
            instance.copy(plugin = ModifierPluginReference("example.plugin", "1.2.3", "a".repeat(64),
                mapOf("example.dependency" to "b".repeat(64))))
        }) }
        val serialized = Json.parseToJsonElement(original.toJson().toString()).jsonObject
        assertEquals(original, RigModifierStack.fromJson(serialized))
    }

    @Test fun modifierStateChangesRevisionAndSurvivesWorkingStoreAndProjectReopen() = runBlocking<Unit> {
        val project = SyntheticProject(temp.resolve("project"), 1, 8, 1)
        val before = project.tree.head().snapshot
        val document = before.copy(rigEdits = before.rigEdits.copy(modifierStack = stack().toJson()))
        val revision = WorkspaceRevisions.of(document)
        assertNotEquals(WorkspaceRevisions.of(before), revision)
        assertEquals(WorkspaceRevisions.reference(document), revision)
        project.tree.commit(project.tree.head().node.id, document, revision, revision, "Add modifiers", "user")
        project.store.persistHistory(SyntheticProject.PROJECT, project.tree.state())
        val loaded = WorkspaceStore(project.store.root).loadHistory(SyntheticProject.PROJECT)!!
        assertEquals(document.rigEdits, loaded.head().snapshot.rigEdits)
        assertEquals(revision, WorkspaceRevisions.of(loaded.head().snapshot))
        val file = temp.resolve("modifiers.psd2live")
        ProjectRepository(writeHeadCache = false).save(project.capture().copy(persistFullHistory = true), file)
        ProjectRepository().open(file, LegacyMigrationPolicy.COMPATIBILITY_ONLY).use { opened ->
            assertEquals(document.rigEdits, opened.history.head().snapshot.rigEdits)
            assertEquals(revision, WorkspaceRevisions.of(opened.history.head().snapshot))
            assertEquals(stack(), RigModifierStack.fromJson(opened.history.head().snapshot.rigEdits.modifierStack!!))
            assertEquals(WorkspaceRevisions.of(before), WorkspaceRevisions.of(opened.history.selections().first().snapshot))
        }
    }

    @Test fun modifierDerivedRasterAssetInSceneSurvivesColdProjectReopen() = runBlocking<Unit> {
        val project = SyntheticProject(temp.resolve("raster-project"), 1, 8, 1)
        val config = PipelineConfig(atlasSize = 64, rigEdits = RigEditOverlay(modifierStack = RigModifierStack().toJson()))
        val document = project.tree.head().snapshot.copy(settings = WorkspaceSettingsCodec.encode(config), rigEdits = config.rigEdits)
        val builder = WorkspacePreviewBuilder()
        val initial = builder.build(document)
        val layer = document.source.layers.single()
        val raster = layer.raster
        val lipRgba = ByteArray(raster.rgba.size) { idx -> if (idx % 4 == 3) 255.toByte() else ((idx * 17 + 31) and 0xFF).toByte() }
        val tileId = "tile:modifier-lip"
        val art = TileArt(tileId, raster.width, raster.height, Bytes.wrap(lipRgba))

        val (poolWithDerived, tileToAssetId) = RigModifierPipeline.ingestModifierTileArt(
            assets = document.assets,
            tileArt = listOf(art),
            nameByTileId = mapOf(tileId to "Lip"),
        )
        val derivedAssetId = assertNotNull(tileToAssetId[tileId])
        val derivedAsset = assertNotNull(poolWithDerived.asset(derivedAssetId))
        assertEquals(AssetOrigin.MODIFIER_DERIVED, derivedAsset.origin)

        val baseScene = SceneStateMapper.fromRig(initial.rig, document.source, poolWithDerived, initial.atlas)
        val existingMesh = baseScene.meshes.single()
        val lipMesh = ArtMeshNode(
            id = "generated-lip",
            name = "Generated Lip",
            assetId = derivedAssetId,
            layerId = null,
            restPositions = existingMesh.restPositions.copyOf(),
            assetUvs = floatArrayOf(0f, 0f, raster.width.toFloat(), 0f, raster.width.toFloat(), raster.height.toFloat(), 0f, raster.height.toFloat())
                .let { if (it.size == existingMesh.restPositions.size) it else existingMesh.assetUvs.copyOf() },
            indices = existingMesh.indices.copyOf(),
            parentDeformerId = existingMesh.parentDeformerId,
            partId = existingMesh.partId,
            drawOrder = existingMesh.drawOrder + 10f,
        )
        val sceneWithLip = baseScene.copy(
            meshes = baseScene.meshes + lipMesh,
            rootChildren = baseScene.rootChildren + SceneChildRef.MeshRef(lipMesh.id),
        )
        val edited = document.withAssets(poolWithDerived).withScene(sceneWithLip)
        val revision = WorkspaceRevisions.of(edited)
        project.tree.commit(project.tree.head().node.id, edited, revision, revision, "Ingest modifier raster", "user")
        project.store.persistHistory(SyntheticProject.PROJECT, project.tree.state())
        val file = temp.resolve("modifier-raster.psd2live")
        ProjectRepository(writeHeadCache = false).save(project.capture(), file)
        ProjectRepository().open(file, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
            val reopenedDoc = opened.history.head().snapshot
            assertEquals(revision, WorkspaceRevisions.of(reopenedDoc))
            val reopenedAsset = assertNotNull(reopenedDoc.assets.asset(derivedAssetId))
            assertEquals(AssetOrigin.MODIFIER_DERIVED, reopenedAsset.origin)
            assertContentEquals(lipRgba, reopenedAsset.pixels.decodeRaster().rgba)
            assertNotNull(reopenedDoc.scene.mesh("generated-lip"))
            val loaded = WorkspacePreviewBuilder().build(reopenedDoc)
            assertTrue(loaded.rig.puppet.drawables.any { it.id.raw == "generated-lip" })
            val ir = RigIrCompiler.compile(loaded, tileArt = true)
            assertTrue(ir.meshes.any { it.id == "generated-lip" })
        }
    }

    @Test fun modifierRigSubtreeSplitsPerInstanceInMerkleTreeV3WithoutDroppingAnyState() {
        val snapshot = buildJsonObject { putJsonObject("rigEdits") { put("modifierStack", stack().toJson()) } }
        val store = InMemoryV3ObjectStore()
        val written = MerkleTreeV3.writeSnapshot(snapshot, store)
        assertEquals(1, written.usedSchemas[ProjectSchemaRegistry.RIG_MODIFIERS])
        assertTrue(ProjectCapabilities.TREE_RIG_SPLIT_V1 in written.usedCapabilities)
        val restored = MerkleTreeV3.readSnapshot(written.rootTreeHash, store).getValue("rigEdits").jsonObject.getValue("modifierStack")
        assertEquals(stack().toJson(), restored)
    }
}
