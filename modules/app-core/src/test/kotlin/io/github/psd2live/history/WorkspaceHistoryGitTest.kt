/** Verifies Git-like refs, branches, tags, diff, squash, reset/GC, cherry-pick, and lazy loading in WorkspaceHistoryTree. */
package io.github.psd2live.history

import java.time.Instant
import kotlin.test.*

class WorkspaceHistoryGitTest {
	private fun newTree(startTime: Instant = Instant.parse("2026-01-01T00:00:00Z")): Pair<WorkspaceHistoryTree<String>, () -> Unit> {
		var seq = 0
		var now = startTime
		val tree = WorkspaceHistoryTree(
			initialSnapshot = "snap-0",
			initialRevisionId = "rev-0",
			initialSnapshotHash = "hash-0",
			clock = { now },
			newId = { "n${seq++}" },
		)
		return tree to { now = now.plusSeconds(60) }
	}

	@Test
	fun resolvesRelativeRefsBranchesTagsAndNodeIds() {
		val (tree, tick) = newTree()
		val n0 = tree.head().node.id
		tick()
		val n1 = tree.commit(n0, "snap-1", "rev-1", "hash-1", "Step 1").node.id
		tick()
		val n2 = tree.commit(n1, "snap-2", "rev-2", "hash-2", "Step 2").node.id
		tick()
		val n3 = tree.commit(n2, "snap-3", "rev-3", "hash-3", "Step 3").node.id

		tree.createBranch("feature", "HEAD~1")
		tree.createTag("v1.0", n1, "First milestone")

		assertEquals(n3, tree.resolveRefId("HEAD"))
		assertEquals(n3, tree.resolveRefId("HEAD~0"))
		assertEquals(n2, tree.resolveRefId("HEAD~1"))
		assertEquals(n2, tree.resolveRefId("HEAD~"))
		assertEquals(n2, tree.resolveRefId("HEAD^"))
		assertEquals(n1, tree.resolveRefId("HEAD~2"))
		assertEquals(n1, tree.resolveRefId("HEAD^^"))
		assertEquals(n0, tree.resolveRefId("HEAD~2^"))
		assertEquals(n3, tree.resolveRefId("main"))
		assertEquals(n1, tree.resolveRefId("main~2"))
		assertEquals(n3, tree.resolveRefId("refs/heads/main"))
		assertEquals(n2, tree.resolveRefId("feature"))
		assertEquals(n1, tree.resolveRefId("feature~1"))
		assertEquals(n1, tree.resolveRefId("v1.0"))
		assertEquals(n1, tree.resolveRefId("refs/tags/v1.0"))
		assertEquals(n0, tree.resolveRefId("v1.0~1"))
		assertEquals(n2, tree.resolveRefId(n2))

		assertFailsWith<IllegalArgumentException> { tree.resolveRefId("HEAD~10") }
		assertFailsWith<IllegalArgumentException> { tree.resolveRefId("HEAD^2") }
		assertFailsWith<IllegalArgumentException> { tree.resolveRefId("does-not-exist") }
	}

	@Test
	fun branchLifecycleAndCheckoutAttachDetachSemantics() {
		val (tree, tick) = newTree()
		val root = tree.head().node.id
		tick()
		val c1 = tree.commit(root, "s1", "r1", "h1", "c1").node.id
		assertEquals("main", tree.activeBranch())
		assertEquals(c1, tree.branches().single { it.name == "main" }.headNodeId)

		tree.createBranch("exp", "HEAD")
		val checked = tree.checkoutRef("exp")
		assertEquals("exp", checked.activeBranch)
		assertFalse(checked.detached)

		tick()
		val c2 = tree.commit(c1, "s2", "r2", "h2", "c2 on exp").node.id
		assertEquals(c2, tree.branches().single { it.name == "exp" }.headNodeId)
		assertEquals(c1, tree.branches().single { it.name == "main" }.headNodeId)

		// Cannot delete active branch
		assertFailsWith<IllegalArgumentException> { tree.deleteBranch("exp") }

		// Switch back to main; deleting unmerged exp requires force=true
		tree.checkoutRef("main")
		assertFailsWith<IllegalArgumentException> { tree.deleteBranch("exp", force = false) }
		assertEquals(c2, tree.deleteBranch("exp", force = true))
		assertFalse(tree.branches().any { it.name == "exp" })

		// Rename active branch updates activeBranch pointer
		tree.renameBranch("main", "trunk")
		assertEquals("trunk", tree.activeBranch())

		// Checking out a node ID detaches HEAD
		val detached = tree.checkoutRef(root)
		assertNull(detached.activeBranch)
		assertTrue(detached.detached)
	}

	@Test
	fun tagsAreImmutableAndRejectInvalidNames() {
		val (tree, _) = newTree()
		val tag = tree.createTag("release/1.0", "HEAD", "Release 1.0")
		assertEquals("release/1.0", tag.name)
		assertEquals("Release 1.0", tag.message)

		assertFailsWith<IllegalArgumentException> { tree.createTag("release/1.0", "HEAD") }
		assertFailsWith<IllegalArgumentException> { tree.createTag("bad name") }
		assertFailsWith<IllegalArgumentException> { tree.createTag("HEAD") }
		assertFailsWith<IllegalArgumentException> { tree.createBranch("bad..name") }

		assertEquals(tag, tree.deleteTag("release/1.0"))
		assertTrue(tree.tags().isEmpty())
	}

	@Test
	fun diffComputesMergeBaseAndShortCircuitsIdenticalSnapshots() {
		val (tree, tick) = newTree()
		val n0 = tree.head().node.id
		tick()
		val n1 = tree.commit(n0, "same", "r1", "hash-same", "left").node.id
		tree.checkoutRef(n0)
		tick()
		val n2 = tree.commit(n0, "same", "r1", "hash-same", "right").node.id

		var differCalled = false
		val identicalDiff = tree.diff(n1, n2, emptyDelta = "EMPTY") { a, b ->
			differCalled = true
			"$a->$b"
		}
		assertTrue(identicalDiff.identical)
		assertFalse(differCalled, "Identical snapshot hashes should skip invoking differ when emptyDelta is provided")
		assertEquals(n0, identicalDiff.commonAncestorId)
		assertEquals(1, identicalDiff.stepsFromAncestor)
		assertEquals(1, identicalDiff.stepsToAncestor)
		assertEquals("EMPTY", identicalDiff.delta)

		tick()
		val n3 = tree.commit(n2, "changed", "r2", "hash-changed", "right-2").node.id
		val realDiff = tree.diff(n1, n3, emptyDelta = "EMPTY") { a, b -> "$a->$b" }
		assertFalse(realDiff.identical)
		assertEquals("same->changed", realDiff.delta)
		assertEquals(1, realDiff.stepsFromAncestor)
		assertEquals(2, realDiff.stepsToAncestor)
	}

	@Test
	fun squashCollapsesRangeWhilePreservingMilestonesAndTags() {
		val (tree, tick) = newTree()
		val n0 = tree.head().node.id
		tick()
		val n1 = tree.commit(n0, "s1", "r1", "h1", "tweak 1").node.id
		tick()
		val n2 = tree.commitMilestone(n1, "s2", "r2", "h2", "milestone checkpoint").node.id
		tick()
		val n3 = tree.commit(n2, "s3", "r3", "h3", "tweak 3").node.id
		tree.createTag("saved-point", n1)

		val squashed = tree.squash(baseRef = n0, tipRef = "HEAD", summary = "Squashed tweaks")
		assertEquals(n0, squashed.baseNodeId)
		assertEquals(n3, squashed.oldTipNodeId)
		assertEquals(listOf(n1, n2, n3), squashed.collapsedNodeIds)
		assertEquals(setOf(n1, n2), squashed.preservedMilestoneIds.toSet())
		assertEquals(n0, squashed.squashedSelection.node.parentId)
		assertEquals(squashed.squashedSelection.node.id, tree.head().node.id)
		assertEquals("s3", tree.head().snapshot)

		// Log from HEAD now walks squashed -> n0 directly
		val logIds = tree.log("HEAD").map { it.node.id }
		assertEquals(listOf(squashed.squashedSelection.node.id, n0), logIds)
	}

	@Test
	fun resetAndGcRespectReflogRetentionAndProtectTagsAndBranches() {
		var now = Instant.parse("2026-01-01T00:00:00Z")
		var seq = 0
		val tree = WorkspaceHistoryTree(
			initialSnapshot = "s0",
			initialRevisionId = "r0",
			initialSnapshotHash = "h0",
			clock = { now },
			newId = { "n${seq++}" },
		)
		val n0 = tree.head().node.id
		now = now.plusSeconds(60)
		val n1 = tree.commit(n0, "s1", "r1", "h1", "c1").node.id
		now = now.plusSeconds(60)
		val n2 = tree.commit(n1, "s2", "r2", "h2", "c2").node.id
		now = now.plusSeconds(60)
		val n3 = tree.commit(n2, "s3", "r3", "h3", "c3").node.id

		// Tag n1 so it is permanently protected
		tree.createTag("keep-n1", n1)
		// Reset main back to n0; n2 and n3 are now only reachable via reflog
		val reset = tree.reset(n0)
		assertTrue(reset.moved)
		assertEquals(n0, tree.head().node.id)
		assertEquals(n0, tree.branches().single { it.name == "main" }.headNodeId)

		// Within 30-day retention window, n2 and n3 are still protected by reflog
		val planWithinWindow = tree.planGc(hotKeepSteps = 200, reflogRetentionDays = 30, now = now.plusSeconds(3600))
		assertTrue(planWithinWindow.unreachableNodeIds.isEmpty())

		// After 31 days, reflog expires -> n2 and n3 become unreachable, while n0 and tagged n1 stay protected
		val future = now.plusSeconds(31L * 24 * 3600)
		val dryRun = tree.prune(hotKeepSteps = 200, reflogRetentionDays = 30, now = future, dryRun = true)
		assertEquals(setOf(n2, n3), dryRun.prunedNodeIds.toSet())
		assertEquals(4, tree.nodes().size, "dryRun must not mutate tree")

		val actual = tree.prune(hotKeepSteps = 200, reflogRetentionDays = 30, now = future, dryRun = false)
		assertEquals(setOf(n2, n3), actual.prunedNodeIds.toSet())
		assertEquals(setOf(n0, n1), tree.nodes().map { it.id }.toSet())
	}

	@Test
	fun cherryPickPlanAndRestoreRefsRoundTrip() {
		val (tree, tick) = newTree()
		val n0 = tree.head().node.id
		tick()
		val n1 = tree.commit(n0, "s1", "r1", "h1", "c1").node.id
		tree.createTag("v1", n1, "tag")
		tree.markMilestone(n1)

		val plan = tree.cherryPickPlan(n1, "HEAD")
		assertEquals(n0, plan.sourceParent.node.id)
		assertEquals(n1, plan.source.node.id)
		assertEquals(n1, plan.target.node.id)
		assertFailsWith<IllegalArgumentException> { tree.cherryPickPlan(n0, "HEAD") }

		val restored = WorkspaceHistoryTree.restore(
			selections = tree.selections(),
			headNodeId = tree.head().node.id,
			refs = tree.refsState(),
		)
		assertEquals(tree.refsState(), restored.refsState())
	}

	@Test
	fun lazySnapshotsAreNeverForcedByLogBranchTagGcSquashOrIdenticalDiff() {
		val baseTime = Instant.parse("2026-01-01T00:00:00Z")
		var forcedLoads = 0
		fun lazySelection(id: String, parentId: String?, idx: Int): WorkspaceHistorySelection<String> {
			val node = WorkspaceHistoryNode(
				id = id,
				parentId = parentId,
				revisionId = "rev-$idx",
				snapshotHash = "hash-$idx",
				summary = "Step $idx",
				actor = "user",
				taskId = null,
				createdAt = baseTime.plusSeconds(idx * 60L),
			)
			return WorkspaceHistorySelection.lazy(node) {
				forcedLoads++
				"snap-$idx"
			}
		}

		val selections = listOf(
			lazySelection("n0", null, 0),
			lazySelection("n1", "n0", 1),
			lazySelection("n2", "n1", 2),
			lazySelection("n3", "n2", 3),
			lazySelection("n4", "n3", 4),
			lazySelection("n5", "n4", 5),
		)
		val tree = WorkspaceHistoryTree.restore(
			selections = selections,
			headNodeId = "n5",
			clock = { baseTime.plusSeconds(1000L) },
		)

		// Log (linear & graph), branch, tag, planGc, identical diff, squashColdHistory, and prune must not load any snapshot.
		assertEquals(2, tree.log(ref = "HEAD", limit = 2).size)
		assertEquals(3, tree.log(includeAllBranches = true, limit = 3).size)
		tree.createBranch("side", "HEAD~2")
		tree.renameBranch("side", "side-renamed")
		tree.createTag("milestone-tag", "n1", "keep me")
		val identical = tree.diff("HEAD~0", "HEAD", emptyDelta = "EMPTY") { a, b -> "$a->$b" }
		assertTrue(identical.identical)
		assertEquals("EMPTY", identical.delta)

		val coldSquash = tree.squashColdHistory(hotKeepSteps = 2, summary = "Squash cold", actor = "user")
		assertNotNull(coldSquash)
		assertEquals(listOf("n1", "n2", "n3"), coldSquash.collapsedNodeIds)
		assertEquals(listOf("n1", "n3"), coldSquash.preservedMilestoneIds)
		// HEAD (rebased n5) -> rebased n4 -> squashedCold -> n0 (4 nodes in linear lineage from HEAD)
		assertEquals(4, tree.log(ref = "HEAD", limit = 20).size)

		// Prune with 0-day reflog retention removes unreachable cold commits (n2, n3, old n4, old n5) while keeping tagged n1 and side-renamed.
		tree.deleteBranch("side-renamed", force = true)
		val plan = tree.planGc(hotKeepSteps = 2, reflogRetentionDays = 0)
		assertTrue("n2" in plan.unreachableNodeIds)
		assertTrue("n3" in plan.unreachableNodeIds)
		assertFalse("n1" in plan.unreachableNodeIds, "Tagged node must stay protected")
		tree.prune(hotKeepSteps = 2, reflogRetentionDays = 0, dryRun = false)

		assertEquals(0, forcedLoads, "Metadata, log, branch, tag, identical diff, cold squash, and GC must never decode lazy snapshots")
	}

	@Test
	fun nonHeadBranchSquashUpdatesBranchNotHeadAndReflogSeqDoesNotCollideAfterRestore() {
		val (tree, tick) = newTree()
		val n0 = tree.head().node.id
		tick()
		val n1 = tree.commit(n0, "s1", "r1", "h1", "main-1").node.id
		tree.createBranch("feature", n0)
		tree.checkoutRef("feature")
		tick()
		val f1 = tree.commit(n0, "f1", "rf1", "hf1", "feat-1").node.id
		tick()
		val f2 = tree.commit(f1, "f2", "rf2", "hf2", "feat-2").node.id

		// Switch back to main, then squash feature while main is checked out.
		tree.checkoutRef("main")
		assertEquals(n1, tree.head().node.id)
		val squashed = tree.squash(baseRef = n0, tipRef = "feature", summary = "Squash feature")
		assertEquals(n1, tree.head().node.id, "Squashing another branch must not move HEAD")
		assertEquals("main", tree.activeBranch())
		assertEquals(squashed.squashedSelection.node.id, tree.branches().single { it.name == "feature" }.headNodeId)
		assertEquals("${HistoryRefsState.HEADS_PREFIX}feature", tree.reflog().last().ref)
		assertEquals(f2, tree.reflog().last().oldNodeId)

		// Restore with pruned reflog whose IDs are higher than list size -> next reflog entry must not collide.
		val sparseRefs = tree.refsState().copy(
			reflog = listOf(
				HistoryReflogEntry("reflog-10", "HEAD", n0, n1, "kept", "user", Instant.parse("2026-01-01T00:05:00Z")),
			),
		)
		val restored = WorkspaceHistoryTree.restore(
			selections = tree.selections(),
			headNodeId = tree.head().node.id,
			refs = sparseRefs,
		)
		restored.createTag("t-check", "HEAD")
		val ids = restored.reflog().map { it.id }
		assertEquals(ids.size, ids.toSet().size, "Restored reflog sequence must not collide with existing IDs: $ids")
		assertEquals("reflog-11", ids.last())
	}
}
