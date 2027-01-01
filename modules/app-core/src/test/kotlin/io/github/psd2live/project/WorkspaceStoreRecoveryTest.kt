/** Verifies recovery checkpoint persistence skips redundant HEAD.json rewrites when the history tree is unchanged. */
package io.github.psd2live.project

import io.github.psd2live.document.*
import io.github.psd2live.document.art.*
import io.github.psd2live.history.WorkspaceHistoryTree
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class WorkspaceStoreRecoveryTest {
	@TempDir lateinit var temp: Path

	@Test
	fun persistRecoveryCheckpointSkipsRedundantHistoryRewritesWhenTreeIsUnchanged() {
		val store = WorkspaceStore(temp.resolve("store"))
		val projectId = "proj-recovery-skip"
		val raster = LayerRaster(4, 4, ByteArray(4 * 4 * 4) { 255.toByte() })
		val layer = WorkspaceSourceLayer(
			LayerId("layer-0"), "Layer 0", "", SourceLayerKind.Raster, true, 0,
			LayerBounds(0, 0, 4, 4), 1f, false, LayerBlend.Normal, ChannelMask.ALL, raster, null, null, false,
		)
		val doc = WorkspaceDocument(
			WorkspaceSourceArt(4, 4, listOf(layer), emptyList()),
			emptyMap(), emptyMap(), emptyMap(), RigEditOverlay.Empty,
		)
		val rev = WorkspaceRevisions.of(doc)
		val tree = WorkspaceHistoryTree(doc, rev, rev)
		val history = tree.state()
		val headFile = store.root.resolve(projectId).resolve("HEAD.json")

		store.persistRecoveryCheckpoint(
			projectId,
			history,
			WorkspaceRecoveryCheckpoint(
				loadingIdentity = "id-1",
				state = "s1",
				historyHead = history.headNodeId,
				presentation = JsonObject(emptyMap()),
				auxiliary = JsonObject(emptyMap()),
				tasks = emptyList(),
			),
		)
		val sentinelTime = FileTime.fromMillis(1_000_000L)
		Files.setLastModifiedTime(headFile, sentinelTime)

		// Second checkpoint with the exact same history tree (e.g. auxiliary-only pose edit) must NOT rewrite HEAD.json.
		store.persistRecoveryCheckpoint(
			projectId,
			history,
			WorkspaceRecoveryCheckpoint(
				loadingIdentity = "id-1",
				state = "s2",
				historyHead = history.headNodeId,
				presentation = JsonObject(emptyMap()),
				auxiliary = JsonObject(emptyMap()),
				tasks = emptyList(),
			),
		)
		assertEquals(sentinelTime, Files.getLastModifiedTime(headFile))
		assertEquals("s2", store.loadRecoveryCheckpoint(projectId)?.state)

		// Once history advances, HEAD.json is updated.
		val updatedDoc = doc.copy(layerVisibility = mapOf("layer-0" to false))
		val updatedRev = WorkspaceRevisions.of(updatedDoc)
		tree.commit(history.headNodeId, updatedDoc, updatedRev, updatedRev, "Hide layer", "user")
		val nextHistory = tree.state()
		store.persistRecoveryCheckpoint(
			projectId,
			nextHistory,
			WorkspaceRecoveryCheckpoint(
				loadingIdentity = "id-1",
				state = "s3",
				historyHead = nextHistory.headNodeId,
				presentation = JsonObject(emptyMap()),
				auxiliary = JsonObject(emptyMap()),
				tasks = emptyList(),
			),
		)
		assertNotEquals(sentinelTime, Files.getLastModifiedTime(headFile))
		assertEquals(nextHistory.headNodeId, store.loadRecoveryCheckpoint(projectId)?.historyHead)
	}
}
