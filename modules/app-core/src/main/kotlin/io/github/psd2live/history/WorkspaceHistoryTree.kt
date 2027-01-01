/** Synchronized append-only workspace history tree with Git-style refs, squash, and GC. */
package io.github.psd2live.history

import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Immutable metadata for one committed workspace state. */
data class WorkspaceHistoryNode(
	val id: String,
	val parentId: String?,
	val revisionId: String,
	val snapshotHash: String,
	val summary: String,
	val actor: String,
	val taskId: String?,
	val createdAt: Instant,
)

/**
 * The state selected by a history operation; the history node itself is never modified.
 *
 * A reopened history reads each snapshot when first used ([lazy]): opening decodes the head, not every revision.
 * Reading it gives the same value every time.
 */
class WorkspaceHistorySelection<T> private constructor(val node: WorkspaceHistoryNode, private val value: Lazy<T>) {
	constructor(node: WorkspaceHistoryNode, snapshot: T) : this(node, lazyOf(snapshot))

	val snapshot: T get() = value.value

	/** Whether [snapshot] has been read; a selection made with its snapshot always has. */
	val isLoaded: Boolean get() = value.isInitialized()

	/** This selection under another [node], its snapshot still read when first used. */
	fun copy(node: WorkspaceHistoryNode = this.node): WorkspaceHistorySelection<T> = WorkspaceHistorySelection(node, value)

	fun copy(node: WorkspaceHistoryNode = this.node, snapshot: T): WorkspaceHistorySelection<T> = WorkspaceHistorySelection(node, snapshot)

	override fun equals(other: Any?): Boolean = other is WorkspaceHistorySelection<*> && other.node == node && other.snapshot == snapshot
	override fun hashCode(): Int = 31 * node.hashCode() + (snapshot?.hashCode() ?: 0)
	override fun toString(): String = "WorkspaceHistorySelection(node=$node, snapshot=${if (isLoaded) snapshot.toString() else "<not read>"})"

	companion object {
		/** A selection whose snapshot [load] reads when first used, once. */
		fun <T> lazy(node: WorkspaceHistoryNode, load: () -> T): WorkspaceHistorySelection<T> =
			WorkspaceHistorySelection(node, kotlin.lazy(LazyThreadSafetyMode.SYNCHRONIZED, load))
	}
}

data class WorkspaceHistoryState<T>(
	val headNodeId: String,
	val selections: List<WorkspaceHistorySelection<T>>,
)

/** Raised when a long-running command tries to commit on a HEAD it did not inspect. */
class StaleWorkspaceHeadException(expected: String, actual: String) :
	IllegalStateException("Workspace HEAD changed: expected $expected, actual $actual")

/**
 * Append-only branch-preserving history for the authoritative workspace snapshot.
 *
 * [T] must be an immutable value (or an immutable content-addressed handle). Committing after a checkout
 * creates a new child and retains every previous child. Checkout only moves HEAD; no API can replace,
 * delete, reorder, or otherwise mutate a node already stored here.
 *
 * Methods are synchronized because an embedded MCP server may execute independent Agent tasks at the
 * same time as UI commands. The expected-HEAD precondition turns that race into an explicit retry rather
 * than a lost update.
 */
class WorkspaceHistoryTree<T> private constructor(
	rootSelection: (WorkspaceHistoryNode) -> WorkspaceHistorySelection<T>,
	initialRevisionId: String,
	initialSnapshotHash: String,
	private val clock: () -> Instant,
	private var newId: () -> String,
) {
	constructor(
		initialSnapshot: T,
		initialRevisionId: String,
		initialSnapshotHash: String,
		clock: () -> Instant = Instant::now,
		newId: () -> String = { "history-${UUID.randomUUID()}" },
	) : this({ node -> WorkspaceHistorySelection(node, initialSnapshot) }, initialRevisionId, initialSnapshotHash, clock, newId)

	private val storedById = linkedMapOf<String, WorkspaceHistorySelection<T>>()
	private var headId: String
	private var capturedSelections = WorkspaceHistorySelections.empty<T>()
	private var activeBranchName: String? = HistoryRefsState.DEFAULT_BRANCH
	private val branchHeads = linkedMapOf<String, String>()
	private val tagEntries = linkedMapOf<String, HistoryTag>()
	private val reflogEntries = mutableListOf<HistoryReflogEntry>()
	private val milestoneIds = linkedSetOf<String>()
	private var reflogSeq = 0L

	init {
		require(initialRevisionId.isNotBlank()) { "Initial revision ID must not be blank" }
		require(initialSnapshotHash.isNotBlank()) { "Initial snapshot hash must not be blank" }
		val root = WorkspaceHistoryNode(
			id = uniqueId(),
			parentId = null,
			revisionId = initialRevisionId,
			snapshotHash = initialSnapshotHash,
			summary = "Workspace opened",
			actor = "system",
			taskId = null,
			createdAt = clock(),
		)
		val selection = rootSelection(root)
		storedById[root.id] = selection
		capturedSelections = capturedSelections.append(selection)
		headId = root.id
		branchHeads[HistoryRefsState.DEFAULT_BRANCH] = root.id
		activeBranchName = HistoryRefsState.DEFAULT_BRANCH
		recordReflog("HEAD", null, root.id, "init: Workspace opened", "system")
	}

	@Synchronized
	fun head(): WorkspaceHistorySelection<T> = storedById.getValue(headId)

	@Synchronized
	fun nodes(): List<WorkspaceHistoryNode> = storedById.values.map { it.node }

	@Synchronized
	fun selections(): List<WorkspaceHistorySelection<T>> = capturedSelections

	@Synchronized
	fun state(): WorkspaceHistoryState<T> = WorkspaceHistoryState(headId, capturedSelections)

	@Synchronized
	fun refsState(): HistoryRefsState = HistoryRefsState(
		activeBranch = activeBranchName,
		branches = branchHeads.toMap(),
		tags = tagEntries.toMap(),
		reflog = reflogEntries.toList(),
		milestones = milestoneIds.toSet(),
	)

	@Synchronized
	fun activeBranch(): String? = activeBranchName

	@Synchronized
	fun branches(): List<HistoryBranch> =
		branchHeads.entries.sortedBy { it.key }.map { (name, id) -> HistoryBranch(name, id) }

	@Synchronized
	fun tags(): List<HistoryTag> = tagEntries.values.sortedBy { it.name }

	@Synchronized
	fun reflog(): List<HistoryReflogEntry> = reflogEntries.toList()

	@Synchronized
	fun milestones(): Set<String> = milestoneIds.toSet()

	@Synchronized
	fun markMilestone(nodeId: String) {
		requireNode(nodeId)
		milestoneIds.add(nodeId)
	}

	@Synchronized
	fun childrenOf(nodeId: String): List<WorkspaceHistoryNode> {
		requireNode(nodeId)
		return storedById.values.map { it.node }.filter { node -> node.parentId == nodeId }
	}

	/** Read an immutable historical snapshot without moving HEAD. */
	@Synchronized
	fun selectionAt(nodeId: String): WorkspaceHistorySelection<T> = requireNode(nodeId)

	/** Resolve a Git-style ref (`HEAD`, `HEAD~1`, `main~2`, `refs/heads/<name>`, `refs/tags/<name>`, branch/tag name, or node ID). */
	@Synchronized
	fun resolveRefId(ref: String): String {
		val trimmed = ref.trim()
		require(trimmed.isNotEmpty()) { "History ref must not be blank" }
		val splitIdx = trimmed.indexOfFirst { it == '~' || it == '^' }
		val basePart = if (splitIdx < 0) trimmed else trimmed.substring(0, splitIdx)
		val suffixPart = if (splitIdx < 0) "" else trimmed.substring(splitIdx)
		var currentId = resolveBaseRef(basePart)
			?: throw IllegalArgumentException("History ref not found: $ref")
		if (suffixPart.isNotEmpty()) {
			currentId = applyRelativeSuffix(ref, currentId, suffixPart)
		}
		return currentId
	}

	/** Resolve a Git-style ref to its immutable [WorkspaceHistorySelection]. */
	@Synchronized
	fun resolveRef(ref: String): WorkspaceHistorySelection<T> = requireNode(resolveRefId(ref))

	/** Append a child of the current HEAD and atomically advance HEAD (and active branch if attached) to it. */
	@Synchronized
	fun commit(
		expectedHeadNodeId: String,
		snapshot: T,
		revisionId: String,
		snapshotHash: String,
		summary: String,
		actor: String = "agent",
		taskId: String? = null,
	): WorkspaceHistorySelection<T> {
		if (expectedHeadNodeId != headId) throw StaleWorkspaceHeadException(expectedHeadNodeId, headId)
		require(revisionId.isNotBlank()) { "Revision ID must not be blank" }
		require(snapshotHash.isNotBlank()) { "Snapshot hash must not be blank" }
		require(summary.isNotBlank()) { "History summary must not be blank" }
		require(actor.isNotBlank()) { "History actor must not be blank" }

		val previousHead = headId
		val node = WorkspaceHistoryNode(
			id = uniqueId(),
			parentId = headId,
			revisionId = revisionId,
			snapshotHash = snapshotHash,
			summary = summary,
			actor = actor,
			taskId = taskId,
			createdAt = clock(),
		)
		val selection = WorkspaceHistorySelection(node, snapshot)
		storedById[node.id] = selection
		capturedSelections = capturedSelections.append(selection)
		headId = node.id
		activeBranchName?.let { branch ->
			branchHeads[branch] = node.id
			recordReflog("${HistoryRefsState.HEADS_PREFIX}$branch", previousHead, node.id, "commit: $summary", actor)
		} ?: recordReflog("HEAD", previousHead, node.id, "commit (detached): $summary", actor)
		return selection
	}

	/** Append a protected milestone commit (checkpoint) that is preserved across squash and GC. */
	@Synchronized
	fun commitMilestone(
		expectedHeadNodeId: String,
		snapshot: T,
		revisionId: String,
		snapshotHash: String,
		summary: String,
		actor: String = "agent",
		taskId: String? = null,
	): WorkspaceHistorySelection<T> {
		val selection = commit(expectedHeadNodeId, snapshot, revisionId, snapshotHash, summary, actor, taskId)
		milestoneIds.add(selection.node.id)
		return selection
	}

	/** Move HEAD to an existing snapshot or ref without changing the tree. */
	@Synchronized
	fun checkout(nodeId: String): WorkspaceHistorySelection<T> = checkoutRef(nodeId).selection

	/** Git-style checkout: attaches HEAD when [ref] names a branch, detaches for node IDs, tags, or relative refs. */
	@Synchronized
	fun checkoutRef(ref: String, actor: String = "agent"): HistoryCheckoutResult<T> {
		val trimmed = ref.trim()
		require(trimmed.isNotEmpty()) { "History ref must not be blank" }
		val previousHead = headId
		val previousBranch = activeBranchName
		val branchTarget = resolveDirectBranchName(trimmed)
		val targetId = if (branchTarget != null) {
			branchHeads.getValue(branchTarget)
		} else {
			resolveRefId(trimmed)
		}
		val stored = requireNode(targetId)
		headId = targetId
		activeBranchName = branchTarget
		val moved = previousHead != targetId || previousBranch != activeBranchName
		if (moved) {
			recordReflog("HEAD", previousHead, targetId, "checkout: moving from ${previousBranch ?: previousHead} to $trimmed", actor)
		}
		return HistoryCheckoutResult(
			selection = stored,
			previousHeadNodeId = previousHead,
			previousBranch = previousBranch,
			activeBranch = activeBranchName,
			detached = activeBranchName == null,
			moved = moved,
		)
	}

	/** Create a new named branch pointing at [targetRef] (defaults to `HEAD`). */
	@Synchronized
	fun createBranch(name: String, targetRef: String = "HEAD", actor: String = "agent"): HistoryBranch {
		val validName = HistoryRefNames.requireValid(name, "Branch")
		require(validName !in branchHeads) { "Branch already exists: $validName" }
		val targetId = resolveRefId(targetRef)
		branchHeads[validName] = targetId
		recordReflog("${HistoryRefsState.HEADS_PREFIX}$validName", null, targetId, "branch: created from $targetRef", actor)
		return HistoryBranch(validName, targetId)
	}

	/** Rename an existing branch; updates active branch pointer if it was checked out. */
	@Synchronized
	fun renameBranch(oldName: String, newName: String, actor: String = "agent"): HistoryBranch {
		val tip = branchHeads[oldName] ?: throw IllegalArgumentException("Branch not found: $oldName")
		val validNew = HistoryRefNames.requireValid(newName, "Branch")
		require(validNew !in branchHeads) { "Branch already exists: $validNew" }
		branchHeads.remove(oldName)
		branchHeads[validNew] = tip
		if (activeBranchName == oldName) activeBranchName = validNew
		recordReflog("${HistoryRefsState.HEADS_PREFIX}$validNew", tip, tip, "branch: renamed from $oldName", actor)
		return HistoryBranch(validNew, tip)
	}

	/** Delete a branch pointer. Refuses to delete the checked-out branch, or unmerged branches unless [force] is true. */
	@Synchronized
	fun deleteBranch(name: String, force: Boolean = false, actor: String = "agent"): String {
		val tip = branchHeads[name] ?: throw IllegalArgumentException("Branch not found: $name")
		require(activeBranchName != name) { "Cannot delete the currently checked-out branch: $name" }
		if (!force) {
			val reachableFromOthers = collectAncestors(
				listOf(headId) +
					branchHeads.filterKeys { it != name }.values +
					tagEntries.values.map { it.nodeId },
			)
			require(tip in reachableFromOthers) {
				"Branch '$name' is not fully merged into HEAD or another ref; pass force=true to delete"
			}
		}
		branchHeads.remove(name)
		recordReflog("${HistoryRefsState.HEADS_PREFIX}$name", tip, headId, "branch: deleted $name", actor)
		return tip
	}

	/** Create an immutable named tag at [targetRef] (defaults to `HEAD`). */
	@Synchronized
	fun createTag(name: String, targetRef: String = "HEAD", message: String = "", actor: String = "agent"): HistoryTag {
		val validName = HistoryRefNames.requireValid(name, "Tag")
		require(validName !in tagEntries) { "Tag already exists and is immutable: $validName" }
		val targetId = resolveRefId(targetRef)
		val tag = HistoryTag(name = validName, nodeId = targetId, message = message, createdAt = clock())
		tagEntries[validName] = tag
		recordReflog("${HistoryRefsState.TAGS_PREFIX}$validName", null, targetId, "tag: created $validName", actor)
		return tag
	}

	/** Delete a named tag. */
	@Synchronized
	fun deleteTag(name: String, actor: String = "agent"): HistoryTag {
		val removed = tagEntries.remove(name) ?: throw IllegalArgumentException("Tag not found: $name")
		recordReflog("${HistoryRefsState.TAGS_PREFIX}$name", removed.nodeId, headId, "tag: deleted $name", actor)
		return removed
	}

	/** Move HEAD (and the active branch pointer if attached) to [targetRef], keeping the old tip in reflog. */
	@Synchronized
	fun reset(targetRef: String, actor: String = "agent"): HistoryResetResult<T> {
		val targetId = resolveRefId(targetRef)
		val stored = requireNode(targetId)
		val previousHead = headId
		val moved = previousHead != targetId
		headId = targetId
		activeBranchName?.let { branch ->
			branchHeads[branch] = targetId
		}
		if (moved) {
			val refName = activeBranchName?.let { "${HistoryRefsState.HEADS_PREFIX}$it" } ?: "HEAD"
			recordReflog(refName, previousHead, targetId, "reset: moving to $targetRef", actor)
		}
		return HistoryResetResult(
			selection = stored,
			previousHeadNodeId = previousHead,
			activeBranch = activeBranchName,
			moved = moved,
		)
	}

	/** Walk commit log from [ref] (or across all nodes when [includeAllBranches] is true) with optional [limit] and [since]. */
	@Synchronized
	fun log(
		ref: String = "HEAD",
		limit: Int = 50,
		since: Instant? = null,
		includeAllBranches: Boolean = false,
	): List<HistoryLogEntry> {
		require(limit >= 1) { "Log limit must be at least 1" }
		val branchesByNode = branchHeads.entries.groupBy({ it.value }, { it.key })
			.mapValues { (_, names) -> names.sorted() }
		val tagsByNode = tagEntries.values.groupBy({ it.nodeId }, { it.name })
			.mapValues { (_, names) -> names.sorted() }

		val result = ArrayList<HistoryLogEntry>(limit.coerceAtMost(storedById.size))
		if (includeAllBranches) {
			for (index in capturedSelections.lastIndex downTo 0) {
				val node = capturedSelections[index].node
				if (since != null && node.createdAt.isBefore(since)) continue
				result.add(
					HistoryLogEntry(
						node = node,
						isHead = node.id == headId,
						branches = branchesByNode[node.id].orEmpty(),
						tags = tagsByNode[node.id].orEmpty(),
						isMilestone = node.id in milestoneIds,
					),
				)
				if (result.size >= limit) break
			}
		} else {
			var cursor: String? = resolveRefId(ref)
			while (cursor != null && result.size < limit) {
				val node = storedById.getValue(cursor).node
				if (since == null || !node.createdAt.isBefore(since)) {
					result.add(
						HistoryLogEntry(
							node = node,
							isHead = node.id == headId,
							branches = branchesByNode[node.id].orEmpty(),
							tags = tagsByNode[node.id].orEmpty(),
							isMilestone = node.id in milestoneIds,
						),
					)
				}
				cursor = node.parentId
			}
		}
		return result
	}

	/** Lowest common ancestor of two resolved refs in this single-root history tree. */
	@Synchronized
	fun mergeBase(leftRef: String, rightRef: String): String {
		val leftId = resolveRefId(leftRef)
		val rightId = resolveRefId(rightRef)
		val leftAncestors = mutableSetOf<String>()
		var cursor: String? = leftId
		while (cursor != null) {
			leftAncestors.add(cursor)
			cursor = storedById.getValue(cursor).node.parentId
		}
		cursor = rightId
		while (cursor != null) {
			if (cursor in leftAncestors) return cursor
			cursor = storedById.getValue(cursor).node.parentId
		}
		error("History tree is disconnected: no common ancestor for $leftRef and $rightRef")
	}

	/** Metadata-only diff plan resolved under lock so snapshot decoding & diffing can run without blocking the tree. */
	data class DiffPlan<T>(
		val fromSelection: WorkspaceHistorySelection<T>,
		val toSelection: WorkspaceHistorySelection<T>,
		val commonAncestorId: String,
		val stepsFromAncestor: Int,
		val stepsToAncestor: Int,
		val identical: Boolean,
	)

	@Synchronized
	fun planDiff(fromRef: String, toRef: String): DiffPlan<T> {
		val fromSelection = resolveRef(fromRef)
		val toSelection = resolveRef(toRef)
		val ancestorId = mergeBase(fromSelection.node.id, toSelection.node.id)
		val stepsFrom = stepsToAncestor(fromSelection.node.id, ancestorId)
		val stepsTo = stepsToAncestor(toSelection.node.id, ancestorId)
		val identical = fromSelection.node.snapshotHash == toSelection.node.snapshotHash
		return DiffPlan(
			fromSelection = fromSelection,
			toSelection = toSelection,
			commonAncestorId = ancestorId,
			stepsFromAncestor = stepsFrom,
			stepsToAncestor = stepsTo,
			identical = identical,
		)
	}

	/** Pure-model diff between two refs; short-circuits snapshot decoding when [emptyDelta] is provided and hashes match. */
	fun <D> diff(
		fromRef: String,
		toRef: String,
		emptyDelta: D? = null,
		differ: (T, T) -> D,
	): HistoryDiffResult<D> {
		val plan = planDiff(fromRef, toRef)
		val delta = if (plan.identical && emptyDelta != null) emptyDelta
		else differ(plan.fromSelection.snapshot, plan.toSelection.snapshot)
		return HistoryDiffResult(
			fromNode = plan.fromSelection.node,
			toNode = plan.toSelection.node,
			commonAncestorId = plan.commonAncestorId,
			stepsFromAncestor = plan.stepsFromAncestor,
			stepsToAncestor = plan.stepsToAncestor,
			identical = plan.identical,
			delta = delta,
		)
	}

	/**
	 * Collapse `[baseRef..tipRef]` into one equivalent commit parented directly on `baseRef`.
	 * Milestones, tagged commits, and other branches inside the range are preserved untouched;
	 * the old tip is recorded in reflog for recovery until GC expires it.
	 *
	 * When [squashedSnapshot] is null (default), the tip's lazy [WorkspaceHistorySelection] is reused directly
	 * without forcing disk decoding of unloaded revisions.
	 */
	@Synchronized
	fun squash(
		baseRef: String,
		tipRef: String = "HEAD",
		summary: String,
		actor: String = "agent",
		squashedSnapshot: ((WorkspaceHistorySelection<T>, WorkspaceHistorySelection<T>) -> T)? = null,
		revisionOf: (T) -> String = { _ -> "" },
		hashOf: (T) -> String = { _ -> "" },
	): HistorySquashResult<T> {
		require(summary.isNotBlank()) { "Squash summary must not be blank" }
		require(actor.isNotBlank()) { "Squash actor must not be blank" }
		val base = resolveRef(baseRef)
		val tip = resolveRef(tipRef)
		require(base.node.id != tip.node.id) { "Base and tip refs resolve to the same node: ${base.node.id}" }

		val chain = mutableListOf<String>()
		var cursor: String? = tip.node.id
		while (cursor != null && cursor != base.node.id) {
			chain.add(cursor)
			cursor = storedById.getValue(cursor).node.parentId
		}
		require(cursor == base.node.id) { "Base ref '$baseRef' (${base.node.id}) is not an ancestor of '$tipRef' (${tip.node.id})" }
		val chronologicalChain = chain.asReversed()

		val tipBranch = resolveDirectBranchName(tipRef.trim())
		val taggedIds = tagEntries.values.mapTo(mutableSetOf()) { it.nodeId }
		val excludedBranch = if (tip.node.id == headId) activeBranchName else tipBranch
		val otherBranchTips = branchHeads.filterKeys { it != excludedBranch }.values.toSet()
		val preservedMilestones = chronologicalChain.filter { id ->
			id in milestoneIds || id in taggedIds || id in otherBranchTips
		}

		val squashedSelection: WorkspaceHistorySelection<T>
		if (squashedSnapshot == null) {
			val squashedNode = WorkspaceHistoryNode(
				id = uniqueId(),
				parentId = base.node.id,
				revisionId = tip.node.revisionId,
				snapshotHash = tip.node.snapshotHash,
				summary = summary,
				actor = actor,
				taskId = null,
				createdAt = clock(),
			)
			// Reuse tip's Lazy<T> handle so squashing cold commits never forces snapshot decoding.
			squashedSelection = tip.copy(node = squashedNode)
		} else {
			val snapshot = squashedSnapshot(base, tip)
			val revId = revisionOf(snapshot).ifBlank { tip.node.revisionId }
			val snapHash = hashOf(snapshot).ifBlank { tip.node.snapshotHash }
			val squashedNode = WorkspaceHistoryNode(
				id = uniqueId(),
				parentId = base.node.id,
				revisionId = revId,
				snapshotHash = snapHash,
				summary = summary,
				actor = actor,
				taskId = null,
				createdAt = clock(),
			)
			squashedSelection = WorkspaceHistorySelection(squashedNode, snapshot)
		}
		val squashedNode = squashedSelection.node
		storedById[squashedNode.id] = squashedSelection
		capturedSelections = capturedSelections.append(squashedSelection)

		if (tip.node.id == headId) {
			val previousHead = headId
			headId = squashedNode.id
			activeBranchName?.let { branch ->
				branchHeads[branch] = squashedNode.id
				recordReflog("${HistoryRefsState.HEADS_PREFIX}$branch", previousHead, squashedNode.id, "squash: $summary", actor)
			} ?: recordReflog("HEAD", previousHead, squashedNode.id, "squash (detached): $summary", actor)
		} else if (tipBranch != null) {
			val previousTip = branchHeads.getValue(tipBranch)
			branchHeads[tipBranch] = squashedNode.id
			recordReflog("${HistoryRefsState.HEADS_PREFIX}$tipBranch", previousTip, squashedNode.id, "squash: $summary", actor)
		}

		return HistorySquashResult(
			squashedSelection = squashedSelection,
			baseNodeId = base.node.id,
			oldTipNodeId = tip.node.id,
			collapsedNodeIds = chronologicalChain,
			preservedMilestoneIds = preservedMilestones,
		)
	}

	/**
	 * Collapse cold commits older than the most recent [hotKeepSteps] commits on `HEAD` into a single equivalent
	 * commit parented on the root, then re-parent the hot tail onto it without decoding any lazy snapshots.
	 * Returns null when the linear history from `HEAD` is already within `hotKeepSteps + 1` commits.
	 */
	@Synchronized
	fun squashColdHistory(
		hotKeepSteps: Int,
		summary: String = "Squash cold history",
		actor: String = "user",
	): HistorySquashResult<T>? {
		require(hotKeepSteps >= 1) { "hotKeepSteps must be at least 1" }
		require(summary.isNotBlank()) { "Squash summary must not be blank" }
		require(actor.isNotBlank()) { "Squash actor must not be blank" }

		val lineage = mutableListOf<WorkspaceHistorySelection<T>>()
		var cursor: String? = headId
		while (cursor != null) {
			val sel = storedById.getValue(cursor)
			lineage.add(sel)
			cursor = sel.node.parentId
		}
		// lineage[0] = HEAD, lineage.last() = root; need at least 2 cold commits between root and hot tail.
		if (lineage.size <= hotKeepSteps + 2) return null

		val root = lineage.last()
		val coldTip = lineage[hotKeepSteps]
		val coldChain = lineage.subList(hotKeepSteps, lineage.size - 1).asReversed() // chronological [oldestCold..coldTip]
		val hotTail = lineage.subList(0, hotKeepSteps).asReversed() // chronological [oldestHot..HEAD]

		val taggedIds = tagEntries.values.mapTo(mutableSetOf()) { it.nodeId }
		val otherBranchTips = branchHeads.filterKeys { it != activeBranchName }.values.toSet()
		val preservedMilestones = coldChain.map { it.node.id }.filter { id ->
			id in milestoneIds || id in taggedIds || id in otherBranchTips
		}

		val squashedColdNode = WorkspaceHistoryNode(
			id = uniqueId(),
			parentId = root.node.id,
			revisionId = coldTip.node.revisionId,
			snapshotHash = coldTip.node.snapshotHash,
			summary = summary,
			actor = actor,
			taskId = null,
			createdAt = clock(),
		)
		val squashedColdSel = coldTip.copy(node = squashedColdNode)
		storedById[squashedColdNode.id] = squashedColdSel
		capturedSelections = capturedSelections.append(squashedColdSel)

		var parentId = squashedColdNode.id
		var newHeadSel = squashedColdSel
		for (hotSel in hotTail) {
			val rebasedNode = hotSel.node.copy(id = uniqueId(), parentId = parentId)
			val rebasedSel = hotSel.copy(node = rebasedNode)
			storedById[rebasedNode.id] = rebasedSel
			capturedSelections = capturedSelections.append(rebasedSel)
			if (hotSel.node.id in milestoneIds) milestoneIds.add(rebasedNode.id)
			parentId = rebasedNode.id
			newHeadSel = rebasedSel
		}

		val previousHead = headId
		headId = newHeadSel.node.id
		activeBranchName?.let { branch ->
			branchHeads[branch] = newHeadSel.node.id
			recordReflog("${HistoryRefsState.HEADS_PREFIX}$branch", previousHead, newHeadSel.node.id, "squash-cold: $summary", actor)
		} ?: recordReflog("HEAD", previousHead, newHeadSel.node.id, "squash-cold (detached): $summary", actor)

		return HistorySquashResult(
			squashedSelection = newHeadSel,
			baseNodeId = root.node.id,
			oldTipNodeId = previousHead,
			collapsedNodeIds = coldChain.map { it.node.id },
			preservedMilestoneIds = preservedMilestones,
		)
	}

	/** Compute reachable vs unreachable history nodes given [hotKeepSteps] and [reflogRetentionDays]. */
	@Synchronized
	fun planGc(
		hotKeepSteps: Int = 200,
		reflogRetentionDays: Int = 30,
		now: Instant = clock(),
	): HistoryGcPlan {
		require(hotKeepSteps >= 1) { "hotKeepSteps must be at least 1" }
		require(reflogRetentionDays >= 0) { "reflogRetentionDays must be >= 0" }
		val cutoff = now.minus(Duration.ofDays(reflogRetentionDays.toLong()))
		val retainedReflog = if (reflogRetentionDays == 0) {
			emptyList()
		} else {
			reflogEntries.filter { !it.timestamp.isBefore(cutoff) }
		}
		val expiredReflogCount = reflogEntries.size - retainedReflog.size

		val roots = linkedSetOf<String>()
		storedById.values.firstOrNull { it.node.parentId == null }?.let { roots.add(it.node.id) }
		roots.add(headId)
		roots.addAll(branchHeads.values)
		roots.addAll(tagEntries.values.map { it.nodeId })
		roots.addAll(milestoneIds)
		for (entry in retainedReflog) {
			entry.oldNodeId?.takeIf { it in storedById }?.let(roots::add)
			if (entry.newNodeId in storedById) roots.add(entry.newNodeId)
		}

		val reachable = collectAncestors(roots)
		val unreachable = storedById.keys.filter { it !in reachable }
		return HistoryGcPlan(
			totalNodeCount = storedById.size,
			reachableNodeIds = reachable,
			unreachableNodeIds = unreachable,
			expiredReflogCount = expiredReflogCount,
			protectedBranchCount = branchHeads.size,
			protectedTagCount = tagEntries.size,
			protectedMilestoneCount = milestoneIds.size,
		)
	}

	/**
	 * Prune unreachable nodes outside HEAD, branches, tags, milestones, and the active reflog retention window.
	 * When [dryRun] is true, no nodes or reflog entries are removed.
	 */
	@Synchronized
	fun prune(
		hotKeepSteps: Int = 200,
		reflogRetentionDays: Int = 30,
		now: Instant = clock(),
		dryRun: Boolean = false,
	): HistoryGcResult {
		val plan = planGc(hotKeepSteps = hotKeepSteps, reflogRetentionDays = reflogRetentionDays, now = now)
		if (dryRun) {
			return HistoryGcResult(
				prunedNodeIds = plan.unreachableNodeIds,
				remainingNodeCount = storedById.size - plan.unreachableNodeIds.size,
				prunedReflogCount = plan.expiredReflogCount,
				protectedBranchCount = plan.protectedBranchCount,
				protectedTagCount = plan.protectedTagCount,
				dryRun = true,
			)
		}
		val cutoff = now.minus(Duration.ofDays(reflogRetentionDays.toLong()))
		if (reflogRetentionDays == 0) {
			reflogEntries.clear()
		} else {
			reflogEntries.removeAll { it.timestamp.isBefore(cutoff) }
		}
		if (plan.unreachableNodeIds.isNotEmpty()) {
			for (id in plan.unreachableNodeIds) {
				storedById.remove(id)
			}
			var rebuilt = WorkspaceHistorySelections.empty<T>()
			for (selection in storedById.values) {
				rebuilt = rebuilt.append(selection)
			}
			capturedSelections = rebuilt
		}
		return HistoryGcResult(
			prunedNodeIds = plan.unreachableNodeIds,
			remainingNodeCount = storedById.size,
			prunedReflogCount = plan.expiredReflogCount,
			protectedBranchCount = plan.protectedBranchCount,
			protectedTagCount = plan.protectedTagCount,
			dryRun = false,
		)
	}

	/** Resolve the `(sourceParent, source, target)` triple needed to replay one commit onto [targetRef]. */
	@Synchronized
	fun cherryPickPlan(sourceRef: String, targetRef: String = "HEAD"): HistoryCherryPickPlan<T> {
		val source = resolveRef(sourceRef)
		val parentId = source.node.parentId
			?: throw IllegalArgumentException("Cannot cherry-pick root history node: ${source.node.id}")
		val parent = requireNode(parentId)
		val target = resolveRef(targetRef)
		return HistoryCherryPickPlan(sourceParent = parent, source = source, target = target)
	}

	private fun resolveDirectBranchName(ref: String): String? = when {
		ref.startsWith(HistoryRefsState.HEADS_PREFIX) ->
			ref.removePrefix(HistoryRefsState.HEADS_PREFIX).takeIf { it in branchHeads }
		ref in branchHeads && ref !in storedById -> ref
		else -> null
	}

	private fun resolveBaseRef(base: String): String? = when {
		base == "HEAD" -> headId
		base.startsWith(HistoryRefsState.HEADS_PREFIX) -> branchHeads[base.removePrefix(HistoryRefsState.HEADS_PREFIX)]
		base.startsWith(HistoryRefsState.TAGS_PREFIX) -> tagEntries[base.removePrefix(HistoryRefsState.TAGS_PREFIX)]?.nodeId
		base in storedById -> base
		base in branchHeads -> branchHeads[base]
		base in tagEntries -> tagEntries[base]?.nodeId
		else -> null
	}

	private fun applyRelativeSuffix(originalRef: String, startId: String, suffix: String): String {
		var currentId = startId
		var index = 0
		while (index < suffix.length) {
			when (val op = suffix[index]) {
				'~' -> {
					index++
					val numStart = index
					while (index < suffix.length && suffix[index].isDigit()) index++
					val steps = if (index == numStart) 1 else suffix.substring(numStart, index).toIntOrNull()
						?: throw IllegalArgumentException("Invalid relative ref '$originalRef'")
					repeat(steps) {
						currentId = storedById.getValue(currentId).node.parentId
							?: throw IllegalArgumentException("History ref '$originalRef' walks past root commit")
					}
				}
				'^' -> {
					index++
					val numStart = index
					while (index < suffix.length && suffix[index].isDigit()) index++
					val parentIndex = if (index == numStart) 1 else suffix.substring(numStart, index).toIntOrNull()
						?: throw IllegalArgumentException("Invalid relative ref '$originalRef'")
					when (parentIndex) {
						0 -> Unit
						1 -> currentId = storedById.getValue(currentId).node.parentId
							?: throw IllegalArgumentException("History ref '$originalRef' walks past root commit")
						else -> throw IllegalArgumentException("History ref '$originalRef' requests parent #$parentIndex, but history nodes have a single parent")
					}
				}
				else -> throw IllegalArgumentException("Unexpected character '$op' in history ref '$originalRef'")
			}
		}
		return currentId
	}

	private fun collectAncestors(seeds: Collection<String>): Set<String> {
		val reachable = linkedSetOf<String>()
		for (seed in seeds) {
			var cursor: String? = seed
			while (cursor != null && cursor in storedById && reachable.add(cursor)) {
				cursor = storedById.getValue(cursor).node.parentId
			}
		}
		return reachable
	}

	private fun stepsToAncestor(nodeId: String, ancestorId: String): Int {
		var steps = 0
		var cursor: String? = nodeId
		while (cursor != null && cursor != ancestorId) {
			steps++
			cursor = storedById.getValue(cursor).node.parentId
		}
		return steps
	}

	private fun recordReflog(ref: String, oldNodeId: String?, newNodeId: String, reason: String, actor: String) {
		reflogSeq++
		reflogEntries.add(
			HistoryReflogEntry(
				id = "reflog-$reflogSeq",
				ref = ref,
				oldNodeId = oldNodeId,
				newNodeId = newNodeId,
				reason = reason,
				actor = actor,
				timestamp = clock(),
			),
		)
	}

	private fun requireNode(nodeId: String): WorkspaceHistorySelection<T> =
		storedById[nodeId] ?: throw IllegalArgumentException("History node not found: $nodeId")

	private fun uniqueId(): String {
		var candidate = newId()
		require(candidate.isNotBlank()) { "History node ID must not be blank" }
		while (candidate in storedById) candidate = newId()
		return candidate
	}

	companion object {
		/** Rehydrate a previously validated append-only tree without creating a synthetic new root. */
		fun <T> restore(
			selections: List<WorkspaceHistorySelection<T>>,
			headNodeId: String,
			clock: () -> Instant = Instant::now,
			newId: () -> String = { "history-${UUID.randomUUID()}" },
			refs: HistoryRefsState? = null,
		): WorkspaceHistoryTree<T> {
			require(selections.isNotEmpty()) { "Persisted history must contain at least one node" }
			val ids = selections.map { it.node.id }
			require(ids.all(String::isNotBlank) && ids.toSet().size == ids.size) { "Persisted history node IDs must be unique and non-blank" }
			val byId = selections.associateBy { it.node.id }
			require(headNodeId in byId) { "Persisted history HEAD does not exist: $headNodeId" }
			require(selections.count { it.node.parentId == null } == 1) { "Persisted history must contain exactly one root" }
			val validated = mutableSetOf<String>()
			for (selection in selections) {
				val node = selection.node
				require(node.revisionId.isNotBlank() && node.snapshotHash.isNotBlank()) { "Persisted history node metadata is incomplete: ${node.id}" }
				node.parentId?.let { parent -> require(parent in byId) { "Persisted history parent is missing: $parent" } }
				val visited = mutableSetOf<String>()
				var cursor: String? = node.id
				while (cursor != null && cursor !in validated) {
					require(visited.add(cursor)) { "Persisted history contains a cycle at $cursor" }
					cursor = byId.getValue(cursor).node.parentId
				}
				validated.addAll(visited)
			}
			val root = selections.single { it.node.parentId == null }
			// Snapshots not read yet stay unread.
			val tree = WorkspaceHistoryTree({ root }, root.node.revisionId, root.node.snapshotHash, clock, newId = { root.node.id })
			tree.storedById.clear()
			tree.capturedSelections = WorkspaceHistorySelections.empty()
			selections.forEach { selection ->
				tree.storedById[selection.node.id] = selection
				tree.capturedSelections = tree.capturedSelections.append(selection)
			}
			tree.headId = headNodeId
			tree.branchHeads.clear()
			tree.tagEntries.clear()
			tree.reflogEntries.clear()
			tree.milestoneIds.clear()
			if (refs != null) {
				refs.branches.forEach { (name, targetId) ->
					if (targetId in byId) tree.branchHeads[name] = targetId
				}
				refs.tags.forEach { (name, tag) ->
					if (tag.nodeId in byId) tree.tagEntries[name] = tag
				}
				tree.reflogEntries.addAll(refs.reflog)
				val maxExistingSeq = refs.reflog.maxOfOrNull { entry ->
					entry.id.removePrefix("reflog-").toLongOrNull() ?: 0L
				} ?: 0L
				tree.reflogSeq = maxOf(refs.reflog.size.toLong(), maxExistingSeq)
				refs.milestones.filterTo(tree.milestoneIds) { it in byId }
				tree.activeBranchName = refs.activeBranch?.takeIf { it in tree.branchHeads }
				if (tree.branchHeads.isEmpty()) {
					tree.branchHeads[HistoryRefsState.DEFAULT_BRANCH] = headNodeId
					tree.activeBranchName = HistoryRefsState.DEFAULT_BRANCH
				}
			} else {
				tree.branchHeads[HistoryRefsState.DEFAULT_BRANCH] = headNodeId
				tree.activeBranchName = HistoryRefsState.DEFAULT_BRANCH
			}
			// Future commits must use the caller's ID source, not the bootstrap root ID supplier.
			tree.newId = newId
			return tree
		}
	}
}
