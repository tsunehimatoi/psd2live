/**
 * Verifies deformer deletion replays consistently across history, project reopen, and MOC3 export.
 */
package io.github.psd2live.core

import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.*
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.*
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeformerDeletionReplayTest {
	@TempDir lateinit var temp: Path

	@Test fun deletionReplaysAcrossHistoryAndProjectReopenAndMocExport() = runBlocking {
		val before = deletionFixture()
		val rig = BuiltRig(before, emptyMap(), emptyMap(), emptyMap(), 32f, 32f, 16f, 16f, emptyList())
		val source = WorkspaceSourceArt(64, 64, emptyList(), emptyList())
		val emptyAtlas = PackedAtlas(emptyList(), emptyMap())
		val beforeScene = SceneStateMapper.fromRig(rig, source, AssetPool.Empty, emptyAtlas)
		val document = WorkspaceDocument(
			source = source,
			layerVisibility = emptyMap(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty,
			scene = beforeScene,
		)
		val revision = WorkspaceRevisions.of(document)
		val history = WorkspaceHistoryTree(document, revision, revision)
		val root = history.head().node.id
		val deletedPuppet = SceneCommandApplier.apply(before, deletionCommand())
		val afterScene = SceneStateMapper.fromRig(rig.copy(puppet = deletedPuppet), source, AssetPool.Empty, emptyAtlas)
		val edited = document.withScene(afterScene)
		val editedRevision = WorkspaceRevisions.of(edited)
		val committed = history.commit(root, edited, editedRevision, editedRevision, "Delete parent rotation", "user")
		val after = replay(edited)
		assertTrue(after.deformers.none { it.id.raw == "parent" })
		assertTrue(before.deformers.any { it.id.raw == "parent" })
		assertSameGeometry(before, after)
		assertSameGeometry(before, replay(history.checkout(root).snapshot))
		assertSameGeometry(after, replay(history.checkout(committed.node.id).snapshot))

		val store = WorkspaceStore(temp.resolve("store"))
		store.persistHistory("deletion", history.state())
		val repository = ProjectRepository(writeHeadCache = false)
		val file = temp.resolve("deletion.psd2live")
		repository.save(ProjectSaveCapture("deletion", history.state(), JsonObject(emptyMap()), null, store), file)
		repository.open(file).use { opened ->
			assertEquals(history.state().selections.map { it.node }, opened.history.state().selections.map { it.node })
			assertEquals(edited.scene.deformers.map { it.id }, opened.history.head().snapshot.scene.deformers.map { it.id })
			assertSameGeometry(before, replay(opened.history.selectionAt(root).snapshot))
			val reopened = replay(opened.history.head().snapshot)
			assertEquals(after.deformers.map { it.id }, reopened.deformers.map { it.id })
			assertSameGeometry(after, reopened)
			assertSameGeometry(after, deletionExport(reopened))
		}
	}

	private fun replay(document: WorkspaceDocument): PuppetModel =
		SceneStateMapper.toPuppetModel(document.scene)

	private fun assertSameGeometry(expected: PuppetModel, actual: PuppetModel) {
		val evaluator = RigDeformationEvaluator()
		val before = evaluator.evaluate(expected, emptyMap()).worldPositions
		val after = evaluator.evaluate(actual, emptyMap()).worldPositions
		assertEquals(before.keys, after.keys)
		for ((id, positions) in before) {
			val result = after.getValue(id)
			assertEquals(positions.size, result.size)
			for (index in positions.indices) assertEquals(positions[index], result[index], 0.001f, "$id component $index")
		}
	}
}
