package io.github.psd2live.application

import io.github.psd2live.document.settings.HistoryCompactionSettings
import io.github.psd2live.document.settings.HistoryCompactionStatus
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.history.HistoryDiffResult
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceMutationResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.withLock
import java.nio.file.Path
import java.time.Instant

/** History DAG, branch/tag/reflog, cherry-pick, reset, squash, and GC operations for [WorkspaceHost]. */

internal suspend fun <V> WorkspaceHost<V>.doCheckoutHistory(
    nodeId: String,
    author: MutationAuthor,
): WorkspaceMutationResult = editMutex.withLock {
    val before = captureForMutation()
    val current = presentation.current()
    val selected = runtime.checkout(before.projectId, before.state, nodeId) { _, document, model ->
        showCommit(model, document, "Checked out history node $nodeId", current, base = null)
    }
    discardEditorQueues()
    scheduleHistoryPersistence(before.projectId)
    presentation.modelPublished(selected.model)
    WorkspaceMutationResult(
        selected.historyHead,
        selected.revision,
        emptyList(),
        "Checked out history node $nodeId",
        applied = before.historyHead != selected.historyHead,
        state = selected.state,
        projectId = selected.projectId,
    )
}

internal fun <V> WorkspaceHost<V>.doHistoryLog(
    ref: String,
    limit: Int,
    since: Instant?,
    includeAllBranches: Boolean,
): WorkspaceHistoryLogResult {
    val (captured, result) = runtime.historyLog(ref, limit, since, includeAllBranches)
    val (refs, entries) = result
    return WorkspaceHistoryLogResult(
        projectId = captured.projectId,
        state = captured.state,
        historyNodeId = captured.historyHead,
        activeBranch = refs.activeBranch,
        detachedHead = refs.activeBranch == null,
        items = entries,
    )
}

internal fun <V> WorkspaceHost<V>.doHistoryCompactionSettings(): HistoryCompactionSettings {
    val fallback = defaultCompactionSettings()
    val captured = runtime.read().runtime.capture ?: return fallback
    return WorkspaceSettingsCodec.decodeHistoryCompaction(captured.document.settings, fallback)
}

internal fun <V> WorkspaceHost<V>.doHistoryCompactionStatus(): HistoryCompactionStatus =
    historyStatus().compactionStatus

internal fun <V> WorkspaceHost<V>.doHistoryStatus(): WorkspaceHistoryStatusSnapshot {
    val read = runtime.read()
    val captured = requireNotNull(read.runtime.capture) { "No workspace is loaded" }
    val historyState = requireNotNull(read.history) { "No workspace is loaded" }
    val refs = read.refs ?: runtime.refs()
    val projectFile = (lifecycle.capture()?.projectFile ?: presentation.current().facts().projectFile)?.let(Path::of)
    val nodeCount = historyState.selections.size
    val packStats = historyStorageHook.inspectStats(projectFile, nodeCount)
    val settings = WorkspaceSettingsCodec.decodeHistoryCompaction(
        captured.document.settings,
        defaultCompactionSettings(),
    )
    val compactionStatus = settings.evaluate(nodeCount, packStats.estimatedHistoryBytes)
    return WorkspaceHistoryStatusSnapshot(
        projectId = captured.projectId,
        state = captured.state,
        headNodeId = captured.historyHead,
        activeBranch = refs.activeBranch,
        detachedHead = refs.activeBranch == null,
        unsavedChanges = captured.dirty,
        nodeCount = nodeCount,
        branchCount = refs.branches.size,
        tagCount = refs.tags.size,
        reflogCount = refs.reflog.size,
        estimatedSizeBytes = packStats.estimatedHistoryBytes,
        compactionStatus = compactionStatus,
        packStats = packStats,
    )
}

internal fun <V> WorkspaceHost<V>.doHistoryDiff(fromRef: String, toRef: String): HistoryDiffResult<WorkspaceDocumentDiff> =
    runtime.historyDiff(fromRef, toRef)

internal suspend fun <V> WorkspaceHost<V>.doHistoryBranch(
    action: String,
    name: String?,
    newName: String?,
    targetRef: String,
    force: Boolean,
    author: MutationAuthor,
): WorkspaceHistoryBranchResult = editMutex.withLock {
    val before = captureForMutation()
    val (captured, result) = runtime.historyBranch(
        projectId = before.projectId,
        action = action,
        name = name,
        newName = newName,
        targetRef = targetRef,
        force = force,
        author = mutationAuthor(author),
    )
    val (changed, branches) = result
    if (changed != null) {
        scheduleHistoryPersistence(before.projectId)
    }
    val refs = runtime.refs()
    WorkspaceHistoryBranchResult(
        projectId = captured.projectId,
        state = captured.state,
        historyNodeId = captured.historyHead,
        action = action,
        activeBranch = refs.activeBranch,
        branches = branches,
        changedBranch = changed,
    )
}

internal suspend fun <V> WorkspaceHost<V>.doHistoryTag(
    action: String,
    name: String?,
    targetRef: String,
    message: String,
    author: MutationAuthor,
): WorkspaceHistoryTagResult = editMutex.withLock {
    val before = captureForMutation()
    val (captured, result) = runtime.historyTag(
        projectId = before.projectId,
        action = action,
        name = name,
        targetRef = targetRef,
        message = message,
        author = mutationAuthor(author),
    )
    val (changed, tags) = result
    if (changed != null) {
        scheduleHistoryPersistence(before.projectId)
    }
    WorkspaceHistoryTagResult(
        projectId = captured.projectId,
        state = captured.state,
        historyNodeId = captured.historyHead,
        action = action,
        tags = tags,
        changedTag = changed,
    )
}

internal suspend fun <V> WorkspaceHost<V>.doCherryPickHistory(
    expectedState: String,
    sourceRef: String,
    summary: String?,
    author: MutationAuthor,
): WorkspaceHistoryCherryPickResult = editMutex.withLock {
    val before = captureForMutation()
    requireExpected(expectedState, before)
    val current = presentation.current()
    if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
    val (commit, sourceNodeId, replayedEntries) = runtime.cherryPickHistory(
        projectId = before.projectId,
        expectedState = before.state,
        sourceRef = sourceRef,
        summary = summary,
        author = mutationAuthor(author),
    ) { _, document, model ->
        showCommit(model, document, summary ?: "Cherry-picked $sourceRef", current, base = null)
    }
    if (commit.applied) {
        discardEditorQueues()
        scheduleHistoryPersistence(before.projectId)
        presentation.modelPublished(commit.capture.model)
    }
    WorkspaceHistoryCherryPickResult(
        projectId = commit.capture.projectId,
        state = commit.capture.state,
        historyNodeId = commit.capture.historyHead,
        revisionId = commit.capture.revision,
        applied = commit.applied,
        sourceNodeId = sourceNodeId,
        replayedJournalEntries = replayedEntries,
    )
}

internal suspend fun <V> WorkspaceHost<V>.doResetHistory(
    expectedState: String,
    targetRef: String,
    author: MutationAuthor,
): WorkspaceHistoryResetResult = editMutex.withLock {
    val before = captureForMutation()
    requireExpected(expectedState, before)
    val current = presentation.current()
    if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
    val (captured, resetResult) = runtime.resetHistory(
        projectId = before.projectId,
        expectedState = before.state,
        targetRef = targetRef,
        author = mutationAuthor(author),
    ) { _, document, model ->
        showCommit(model, document, "Reset history to $targetRef", current, base = null)
    }
    if (resetResult.moved) {
        discardEditorQueues()
        scheduleHistoryPersistence(before.projectId)
        presentation.modelPublished(captured.model)
    }
    WorkspaceHistoryResetResult(
        projectId = captured.projectId,
        state = captured.state,
        historyNodeId = captured.historyHead,
        revisionId = captured.revision,
        applied = resetResult.moved,
        previousNodeId = resetResult.previousHeadNodeId,
        activeBranch = resetResult.activeBranch,
    )
}

internal suspend fun <V> WorkspaceHost<V>.doSquashHistory(
    expectedState: String,
    baseRef: String,
    tipRef: String,
    summary: String,
    author: MutationAuthor,
): WorkspaceHistorySquashResult = editMutex.withLock {
    val before = captureForMutation()
    requireExpected(expectedState, before)
    val current = presentation.current()
    if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
    val (captured, squashResult) = runtime.squashHistory(
        projectId = before.projectId,
        expectedState = before.state,
        baseRef = baseRef,
        tipRef = tipRef,
        summary = summary,
        author = mutationAuthor(author),
    ) { _, document, model ->
        showCommit(model, document, summary, current, base = null)
    }
    discardEditorQueues()
    scheduleHistoryPersistence(before.projectId)
    presentation.modelPublished(captured.model)
    WorkspaceHistorySquashResult(
        projectId = captured.projectId,
        state = captured.state,
        historyNodeId = captured.historyHead,
        revisionId = captured.revision,
        applied = true,
        baseNodeId = squashResult.baseNodeId,
        oldTipNodeId = squashResult.oldTipNodeId,
        collapsedNodeIds = squashResult.collapsedNodeIds,
        preservedMilestoneIds = squashResult.preservedMilestoneIds,
    )
}

internal suspend fun <V> WorkspaceHost<V>.doSquashColdHistory(
    hotKeepSteps: Int,
    summary: String,
    author: MutationAuthor,
): WorkspaceHistorySquashResult? = editMutex.withLock {
    val before = captureForMutation()
    val current = presentation.current()
    if (current.facts().analyzing || current.facts().generating) throw WorkspaceBusy()
    val (captured, squashResult) = runtime.squashColdHistory(
        projectId = before.projectId,
        hotKeepSteps = hotKeepSteps,
        summary = summary,
        author = mutationAuthor(author),
    ) { _, document, model ->
        showCommit(model, document, summary, current, base = null)
    }
    if (squashResult == null) return@withLock null
    discardEditorQueues()
    scheduleHistoryPersistence(before.projectId)
    presentation.modelPublished(captured.model)
    WorkspaceHistorySquashResult(
        projectId = captured.projectId,
        state = captured.state,
        historyNodeId = captured.historyHead,
        revisionId = captured.revision,
        applied = true,
        baseNodeId = squashResult.baseNodeId,
        oldTipNodeId = squashResult.oldTipNodeId,
        collapsedNodeIds = squashResult.collapsedNodeIds,
        preservedMilestoneIds = squashResult.preservedMilestoneIds,
    )
}

internal suspend fun <V> WorkspaceHost<V>.doRunHistoryGc(
    dryRun: Boolean,
    repack: Boolean,
    hotKeepSteps: Int?,
    reflogRetentionDays: Int?,
): WorkspaceHistoryGcResult = editMutex.withLock {
    val before = captureForMutation()
    val settings = historyCompactionSettings()
    val effectiveHotKeep = hotKeepSteps ?: settings.historyHotKeepSteps
    val effectiveRetention = reflogRetentionDays ?: settings.historyReflogRetentionDays
    val (captured, prunePair) = runtime.pruneHistory(
        projectId = before.projectId,
        hotKeepSteps = effectiveHotKeep,
        reflogRetentionDays = effectiveRetention,
        dryRun = dryRun,
    )
    val (gcResult, reachableIds) = prunePair
    val projectFile = (lifecycle.capture()?.projectFile ?: presentation.current().facts().projectFile)?.let(Path::of)
    val storageOutcome = runInterruptible(Dispatchers.IO) {
        historyStorageHook.runGcAndRepack(
            projectFile = projectFile,
            reachableNodeIds = reachableIds,
            repack = repack,
            dryRun = dryRun,
        )
    }
    if (!dryRun && (gcResult.prunedNodeIds.isNotEmpty() || gcResult.prunedReflogCount > 0)) {
        scheduleHistoryPersistence(before.projectId)
    }
    WorkspaceHistoryGcResult(
        projectId = captured.projectId,
        state = captured.state,
        historyNodeId = captured.historyHead,
        dryRun = dryRun,
        prunedNodeIds = gcResult.prunedNodeIds,
        remainingNodeCount = gcResult.remainingNodeCount,
        prunedReflogEntries = gcResult.prunedReflogCount,
        protectedBranchCount = gcResult.protectedBranchCount,
        protectedTagCount = gcResult.protectedTagCount,
        reclaimedBytes = storageOutcome.reclaimedBytes,
        repacked = storageOutcome.repacked,
    )
}

internal suspend fun <V> WorkspaceHost<V>.doPruneUnusedBranches(
    dryRun: Boolean,
    author: MutationAuthor,
): List<String> = editMutex.withLock {
    val before = captureForMutation()
    val pruned = runtime.pruneUnusedBranches(before.projectId, dryRun, mutationAuthor(author))
    if (!dryRun && pruned.isNotEmpty()) {
        scheduleHistoryPersistence(before.projectId)
    }
    pruned
}
