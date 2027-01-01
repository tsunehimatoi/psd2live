/**
 * Integration scenario verifying branching history, undo/redo, topology undo, and v3 archive
 * persistence with content-addressed commit trees and no legacy rig/revisions entries.
 */
package io.github.psd2live.scenario

import io.github.psd2live.project.ProjectRepository
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.DrawableId
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.test.Test

/**
 * A long session's history: many sequential edits, undone part way, a new branch started,
 * the old branch checked out again, a topology edit undone, and the whole tree saved and reopened. Every node shows
 * the same rig whichever way it is reached, and a cold build after reopening agrees with the live one.
 */
@org.junit.jupiter.api.Tag("integration")
class HistoryScenario {
	@TempDir lateinit var temp: Path

	@Test fun branchesPastCheckpointsUndoAndReopen() = Studio.run(temp, Characters.head(physics = false), checks = setOf(Studio.Check.REPLAY)) {
		val batchCount = 12
		repeat(batchCount + 3) { edit("axis $it", "parameter_create", req("parameter_id" to "P$it", "name" to "P$it")) }
		expect("parameters", (0 until batchCount + 3).all { i -> puppet.parameters.any { it.id.raw == "P$i" } }) {
			"not all created parameters are present in the model"
		}
		val tip = now; val tipHash = hash()
		repeat(4) { undo("undo $it") }
		val fork = now
		expect("undone", puppet.parameters.none { it.id.raw == "P$batchCount" }) { "undo kept a later axis" }
		val face = DrawableId(mesh("face"))
		edit("subdivide the face's first triangle", "canvas_topology", req("id" to face.raw, "action" to "subdivide",
			"vertices" to puppet.drawables.single { it.id == face }.mesh!!.indices.take(3).toList()))
		val branch = now; val branchHash = hash()
		expect("branch", branch.historyHead != tip.historyHead && head().parentId == fork.historyHead) { "the edit after undo did not start a branch" }
		checkout("back to the first branch", tip.historyHead)
		expect("first branch", hash() == tipHash) { "the first branch's tip shows another rig" }
		Oracles.replays(this, "first branch")
		checkout("to the new branch", branch.historyHead)
		expect("new branch", hash() == branchHash) { "the new branch's tip shows another rig" }
		undo("undo the topology edit")
		expect("topology undone", hash() == Oracles.hash(fork.model.rig.puppet)) { "undoing the topology edit did not restore the mesh" }
		redo("redo it", child = branch.historyHead)
		// Saved v3 archive persists the full commit tree in content-addressed storage without legacy rig/revisions blobs.
		val savedArchive = save("save the branches")
		val stats = ProjectRepository().inspectStats(savedArchive)
		expect("v3 history", stats != null && stats.historyNodeCount == runtime.history().selections.size) {
			"saved v3 archive history count mismatch: $stats vs ${runtime.history().selections.size}"
		}
		val legacyRigEntries = ZipFile(savedArchive.toFile()).use { zip ->
			zip.entries().toList().map { it.name }.filter { it.startsWith("rig/revisions/") }
		}
		expect("no legacy revisions", legacyRigEntries.isEmpty()) { "unexpected legacy rig/revisions entries: $legacyRigEntries" }
		reopen()
		expect("reopened", hash() == branchHash) { "the reopened branch tip differs" }
		checkout("first branch after reopening", tip.historyHead)
		expect("reopened", hash() == tipHash) { "the reopened first branch differs" }
		Oracles.replays(this, "first branch after reopening")
	}
}
