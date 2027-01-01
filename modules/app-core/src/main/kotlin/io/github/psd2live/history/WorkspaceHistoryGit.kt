/** Git-style ref, branch, tag, reflog, diff, squash, GC, and cherry-pick models for history trees. */
package io.github.psd2live.history

import java.time.Instant

/** Named branch pointer (`refs/heads/<name>`). */
data class HistoryBranch(
	val name: String,
	val headNodeId: String,
)

/** Immutable named tag (`refs/tags/<name>`); permanently protected from GC until explicitly deleted. */
data class HistoryTag(
	val name: String,
	val nodeId: String,
	val message: String = "",
	val createdAt: Instant = Instant.EPOCH,
)

/** One reflog transition entry used for recovery within the configured retention window. */
data class HistoryReflogEntry(
	val id: String,
	val ref: String,
	val oldNodeId: String?,
	val newNodeId: String,
	val reason: String,
	val actor: String,
	val timestamp: Instant,
)

/** Serializable Git-style reference metadata stored alongside a [WorkspaceHistoryTree]. */
data class HistoryRefsState(
	val activeBranch: String? = DEFAULT_BRANCH,
	val branches: Map<String, String> = emptyMap(),
	val tags: Map<String, HistoryTag> = emptyMap(),
	val reflog: List<HistoryReflogEntry> = emptyList(),
	val milestones: Set<String> = emptySet(),
) {
	companion object {
		const val DEFAULT_BRANCH = "main"
		const val HEADS_PREFIX = "refs/heads/"
		const val TAGS_PREFIX = "refs/tags/"
	}
}

/** One log entry decorated with branch, tag, milestone, and HEAD markers. */
data class HistoryLogEntry(
	val node: WorkspaceHistoryNode,
	val isHead: Boolean,
	val branches: List<String>,
	val tags: List<String>,
	val isMilestone: Boolean,
)

/** Result of checking out a ref (branch, tag, node ID, or relative ref). */
data class HistoryCheckoutResult<T>(
	val selection: WorkspaceHistorySelection<T>,
	val previousHeadNodeId: String,
	val previousBranch: String?,
	val activeBranch: String?,
	val detached: Boolean,
	val moved: Boolean,
)

/** Result of resetting HEAD (and active branch if attached) to a resolved target ref. */
data class HistoryResetResult<T>(
	val selection: WorkspaceHistorySelection<T>,
	val previousHeadNodeId: String,
	val activeBranch: String?,
	val moved: Boolean,
)

/** Pure-model diff envelope between two resolved refs. */
data class HistoryDiffResult<D>(
	val fromNode: WorkspaceHistoryNode,
	val toNode: WorkspaceHistoryNode,
	val commonAncestorId: String,
	val stepsFromAncestor: Int,
	val stepsToAncestor: Int,
	val identical: Boolean,
	val delta: D,
)

/** Result of squashing `[base..tip]` into a single equivalent commit while preserving milestones/tags. */
data class HistorySquashResult<T>(
	val squashedSelection: WorkspaceHistorySelection<T>,
	val baseNodeId: String,
	val oldTipNodeId: String,
	val collapsedNodeIds: List<String>,
	val preservedMilestoneIds: List<String>,
)

/** Dry-run reachability analysis for history garbage collection. */
data class HistoryGcPlan(
	val totalNodeCount: Int,
	val reachableNodeIds: Set<String>,
	val unreachableNodeIds: List<String>,
	val expiredReflogCount: Int,
	val protectedBranchCount: Int,
	val protectedTagCount: Int,
	val protectedMilestoneCount: Int,
)

/** Result of pruning unreachable nodes and expired reflog entries. */
data class HistoryGcResult(
	val prunedNodeIds: List<String>,
	val remainingNodeCount: Int,
	val prunedReflogCount: Int,
	val protectedBranchCount: Int,
	val protectedTagCount: Int,
	val dryRun: Boolean,
)

/** Resolved inputs for replaying one commit's delta (`sourceParent -> source`) onto `target`. */
data class HistoryCherryPickPlan<T>(
	val sourceParent: WorkspaceHistorySelection<T>,
	val source: WorkspaceHistorySelection<T>,
	val target: WorkspaceHistorySelection<T>,
)

/** Validation rules for Git-compatible branch and tag names. */
object HistoryRefNames {
	private val forbiddenChars = setOf('~', '^', ':', '?', '*', '[', '\\')

	fun requireValid(name: String, kind: String = "Ref"): String {
		require(name.isNotBlank()) { "$kind name must not be blank" }
		require(name == name.trim()) { "$kind name must not have leading or trailing whitespace: '$name'" }
		require(name != "HEAD") { "$kind name cannot be 'HEAD'" }
		require(!name.startsWith('-')) { "$kind name must not start with '-': '$name'" }
		require(!name.startsWith('/') && !name.endsWith('/')) { "$kind name must not start or end with '/': '$name'" }
		require("//" !in name && ".." !in name && "@{" !in name) { "$kind name contains forbidden sequence: '$name'" }
		require(name.none { it.isWhitespace() || it.isISOControl() || it in forbiddenChars }) {
			"$kind name contains forbidden character: '$name'"
		}
		require(!name.endsWith(".lock") && !name.endsWith('.')) { "$kind name must not end with '.' or '.lock': '$name'" }
		return name
	}
}
