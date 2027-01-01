/**
 * Verifies AtlasStateCodec round-trips and revision identity preservation for
 * extracted document values across workspace persistence.
 */
package io.github.psd2live.project

import io.github.psd2live.document.*
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandOverride
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasPageSpec
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.scenario.Characters
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class DocumentContractsTest {
    @TempDir lateinit var directory: Path

    @Test fun extractedValuesKeepStoredJsonAndRevisionIdentity() {
        val packConfig = AtlasPackConfig(pageSize = 2048, maxPages = 2, safetyMarginPx = 4)
        val plan = AtlasLayoutPlan(
            mode = AtlasMode.MANUAL,
            config = packConfig,
            fit = 1f,
            pages = listOf(AtlasPageSpec(0, 2048, 2048)),
            placements = mapOf(
                "face" to AtlasIslandPlacement(
                    islandId = "face",
                    assetId = AssetId("asset_face"),
                    meshIds = listOf("face"),
                    page = 0,
                    x = 3,
                    y = 4,
                    width = 16,
                    height = 16,
                    sourceX = 0,
                    sourceY = 0,
                    sourceWidth = 16,
                    sourceHeight = 16,
                    scaleX = 1f,
                    scaleY = 1f,
                    rotationDeg = 90f,
                    kind = AtlasIslandKind.NORMAL,
                    safetyMarginPx = 4,
                ),
            ),
        )
        val atlas = AtlasState(
            mode = AtlasMode.MANUAL,
            config = packConfig,
            overrides = mapOf("face" to AtlasIslandOverride(density = 0.5f, locked = true)),
            plan = plan,
        )
        val encodedAtlas = assertNotNull(AtlasStateCodec.encode(atlas))
        assertEquals(atlas, AtlasStateCodec.decode(encodedAtlas))

        val original = Characters.head(physics = false)
        val layers = original.source.layers.map { layer ->
            (WorkspaceSourceLayer.copyOf(layer, layer.order) as WorkspaceSourceLayer).copy(
                layerTransform = LayerTransform(1.25f, 0f, 0f, .75f, 3f, -2f), sourceAssetId = "asset", derived = true)
        }
        val document = original.copy(
            source = WorkspaceSourceArt(64, 64, layers, original.source.groups),
            atlas = atlas,
        ).withIngestedAssets()
        val revision = WorkspaceRevisions.of(document)
        val tree = WorkspaceHistoryTree(document, revision, revision)
        val store = WorkspaceStore(directory)
        store.persistHistory("contracts", tree.state())
        val restored = WorkspaceStore(directory).loadHistory("contracts")!!.head().snapshot
        assertEquals(revision, WorkspaceRevisions.of(restored))
        assertEquals(atlas, restored.atlas)
        for ((before, after) in document.source.layers.zip(restored.source.layers)) {
            assertEquals(before.id, after.id)
            assertEquals(before.transform, after.transform)
            assertEquals(before.storedCanvasRect, after.storedCanvasRect)
            assertContentEquals(before.raster.rgba, after.raster.rgba)
        }
    }
}
