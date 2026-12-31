package io.github.psd2live.application

import io.github.psd2live.history.HistoryBranch
import io.github.psd2live.history.HistoryDiffResult
import io.github.psd2live.history.HistoryGcResult
import io.github.psd2live.history.HistoryLogEntry
import io.github.psd2live.history.HistoryRefsState
import io.github.psd2live.history.HistoryResetResult
import io.github.psd2live.history.HistorySquashResult
import io.github.psd2live.history.HistoryTag
import io.github.psd2live.history.WorkspaceHistoryState
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceRevisions
import java.time.Instant
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/** A conflict is recoverable by inspecting the current workspace, never by overwriting it. */
internal class WorkspaceConflict(val expectedState: String, val actualState: String) :
    IllegalStateException("Workspace changed: expected $expectedState, actual $actualState")

/** Model and document belong to one captured version; queries never assemble these independently. */
internal data class WorkspaceCapture<M>(
    val projectId: String,
    val state: String,
    val historyHead: String,
    val revision: String,
    val document: WorkspaceDocument,
    val model: M,
    val auxiliary: JsonObject,
    val dirty: Boolean,
    val loadingIdentity: String,
    val observation: io.github.psd2live.util.WorkspacePublishedObservation? = null,
)

internal data class WorkspaceRuntimeState<M>(
    val state: String,
    val capture: WorkspaceCapture<M>? = null,
)

/** A read keeps the history tree and committed aggregate from one instant, including unloaded state. */
internal data class WorkspaceReadCapture<M>(
    val runtime: WorkspaceRuntimeState<M>,
    val history: WorkspaceHistoryState<WorkspaceDocument>?,
    val refs: HistoryRefsState? = null,
)

/** An edit only constructs a candidate document. It cannot publish history or change the live model. */
internal fun interface WorkspaceDocumentEdit<M> {
    suspend fun apply(document: WorkspaceDocument, model: M): WorkspaceDocument
}

/** A private candidate of everything one edit may change: the document and the auxiliary data beside it. */
internal data class WorkspaceDraft(val document: WorkspaceDocument, val auxiliary: JsonObject)

/** Like [WorkspaceDocumentEdit], for edits that also move auxiliary data such as authored poses. */
internal fun interface WorkspaceDraftEdit<M> {
    suspend fun apply(draft: WorkspaceDraft, model: M): WorkspaceDraft
}

internal data class WorkspaceCommit<M>(val capture: WorkspaceCapture<M>, val applied: Boolean, val geometryDiagnostics: JsonObject? = null)

/** A rebuilt private candidate; preparation has no history, projection or persistence effects. */
internal data class WorkspacePreparedDraft<M>(val before: WorkspaceCapture<M>, val draft: WorkspaceDraft, val model: M,
    val observation: WorkspaceEditObservation.Trace? = null)

/** A validated, immutable installation candidate. Preparing it never touches the live runtime. */
internal class WorkspaceInstallation private constructor(
    val history: WorkspaceHistoryState<WorkspaceDocument>,
) {
    companion object {
        fun prepare(document: WorkspaceDocument, history: WorkspaceHistoryState<WorkspaceDocument>? = null): WorkspaceInstallation {
            val revision = WorkspaceRevisions.of(document)
            val replacement = history?.let { WorkspaceHistoryTree.restore(it.selections, it.headNodeId) }
                ?: WorkspaceHistoryTree(document, revision, revision)
            require(WorkspaceRevisions.of(replacement.head().snapshot) == revision) {
                "Loaded document does not match history HEAD"
            }
            return WorkspaceInstallation(replacement.state())
        }
    }
}

/**
 * Authoritative document/model/history owner, usable without Compose or MCP.
 * Expensive preparation runs outside the state lock. Both entry and commit check the same opaque
 * state token, including a load generation, so even reopening the same project rejects old work.
 */
internal class WorkspaceRuntime<M>(
    private val rebuild: suspend (WorkspaceDocument) -> M,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    /**
     * Builds a draft's next candidate from the candidate before it, when the builder can use it: entries added to the
     * journal act on its rig, and a regeneration merges onto it. [rebuild] otherwise.
     */
    private val rebuildFrom: (suspend (WorkspaceDocument, M) -> M)? = null,
    private val onCommitted: (WorkspaceReadCapture<M>) -> Unit = {},
) {
    private val lock = Any()
    private val instanceId = newId()
    private var generation = 0L
    private var version = 0L
    private var tree: WorkspaceHistoryTree<WorkspaceDocument>? = null
    private val buildCacheOwners = java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<io.github.psd2live.core.ModifierBuildCacheOwner, Boolean>())
    private val mutableState = MutableStateFlow(WorkspaceRuntimeState<M>(token()))
    /** For tests: runs between a commit's [commitPrepared] beforeCommit and its publication. */
    @Volatile internal var beforePublish: (() -> Unit)? = null
    @Volatile private var publishedRead = WorkspaceReadCapture(mutableState.value, null)
    val state: StateFlow<WorkspaceRuntimeState<M>> = mutableState.asStateFlow()

    fun capture(): WorkspaceCapture<M> = mutableState.value.capture
        ?: throw IllegalStateException("No workspace is loaded")

    /** Sessions can survive auxiliary pose changes while rejecting even the same archive reopened. */
    fun sameLoadGeneration(left: WorkspaceCapture<M>, right: WorkspaceCapture<M>): Boolean =
        left.loadingIdentity == right.loadingIdentity

    /** Freeze auxiliary resources under the same lock that publishes their catalog. */
    fun <T> withCapture(read: (WorkspaceCapture<M>) -> T): T = synchronized(lock) { read(capture()) }

    /** One immutable publication: UI notifications can read it without reversing the commit lock order. */
    fun read(): WorkspaceReadCapture<M> = publishedRead

    fun history(): WorkspaceHistoryState<WorkspaceDocument> = synchronized(lock) {
        requireNotNull(tree) { "No workspace is loaded" }.state()
    }

    /** Saving must not pair one version's model/document with a newer history HEAD. */
    fun history(expectedState: String): WorkspaceHistoryState<WorkspaceDocument> = synchronized(lock) {
        checkState(expectedState)
        requireNotNull(tree) { "No workspace is loaded" }.state()
    }

    /** Restore existing IDs and revisions; installation never synthesizes a replacement history. */
    fun install(
        expectedState: String,
        projectId: String,
        document: WorkspaceDocument,
        model: M,
        history: WorkspaceHistoryState<WorkspaceDocument>? = null,
        auxiliary: JsonObject = JsonObject(emptyMap()),
        discardUnsaved: Boolean = false,
        dirty: Boolean = false,
        refs: HistoryRefsState? = null,
        beforeInstall: () -> Unit = {},
    ): WorkspaceCapture<M> = commitModel(model) {
        checkState(expectedState)
        require(projectId.isNotBlank()) { "Project ID must not be blank" }
        if (mutableState.value.capture?.dirty == true && !discardUnsaved) throw WorkspaceUnsavedChanges()
        val replacement = history?.let { WorkspaceHistoryTree.restore(it.selections, it.headNodeId, refs = refs) }
            ?: WorkspaceRevisions.of(document).let { WorkspaceHistoryTree(document, it, it) }
        val head = replacement.head()
        require(WorkspaceRevisions.of(head.snapshot) == WorkspaceRevisions.of(document)) {
            "Loaded document does not match history HEAD"
        }
        beforeInstall()
        generation++
        version = 0
        tree = replacement
        publish(WorkspaceCapture(projectId, token(), head.node.id, head.node.revisionId,
            head.snapshot, model, auxiliary, dirty, "$instanceId:$generation")).also {
            releaseBuildCachesExcept(model)
        }
    }

    /** Only publication and projection run on the caller's thread; hashing was done by [WorkspaceInstallation.prepare]. */
    fun installPrepared(
        expectedState: String,
        projectId: String,
        installation: WorkspaceInstallation,
        model: M,
        auxiliary: JsonObject = JsonObject(emptyMap()),
        discardUnsaved: Boolean = false,
        dirty: Boolean = false,
        beforeInstall: () -> Unit = {},
    ): WorkspaceCapture<M> {
        // Each installation owns its mutable tree, even if a prepared candidate is used twice.
        val replacement = WorkspaceHistoryTree.restore(installation.history.selections, installation.history.headNodeId)
        val head = replacement.head()
        return commitModel(model) {
            checkState(expectedState)
            require(projectId.isNotBlank()) { "Project ID must not be blank" }
            if (mutableState.value.capture?.dirty == true && !discardUnsaved) throw WorkspaceUnsavedChanges()
            beforeInstall()
            generation++
            version = 0
            tree = replacement
            publish(WorkspaceCapture(projectId, token(), head.node.id, head.node.revisionId,
                head.snapshot, model, auxiliary, dirty, "$instanceId:$generation")).also {
                releaseBuildCachesExcept(model)
            }
        }
    }

    fun close(expectedState: String, discardUnsaved: Boolean = false) = synchronized(lock) {
        checkState(expectedState)
        if (mutableState.value.capture?.dirty == true && !discardUnsaved) throw WorkspaceUnsavedChanges()
        releaseBuildCachesExcept(null)
        generation++
        version = 0
        tree = null
        val unloaded = WorkspaceRuntimeState<M>(token())
        publishedRead = WorkspaceReadCapture(unloaded, null)
        mutableState.value = unloaded
    }

    /** One isolated draft, one successful commit. A failed edit or rebuild never publishes a prefix. */
    suspend fun execute(
        projectId: String,
        expectedState: String,
        summary: String,
        author: MutationAuthor,
        edits: List<WorkspaceDocumentEdit<M>>,
        taskId: String? = null,
        editFailure: (Int, Exception) -> Exception = { _, failure -> failure },
        beforeCommit: (WorkspaceCapture<M>, WorkspaceDocument, M) -> Unit = { _, _, _ -> },
    ): WorkspaceCommit<M> = executeDraft(projectId, expectedState, summary, author,
        edits.map { edit -> WorkspaceDraftEdit { draft, model -> draft.copy(document = edit.apply(draft.document, model)) } },
        taskId, editFailure) { capture, draft, model -> beforeCommit(capture, draft.document, model) }

    /**
     * Document and auxiliary data move together: each edit sees the previous candidate of both and one CAS
     * publishes them, so a document is never committed ahead of the poses that belong to it.
     */
    suspend fun executeDraft(
        projectId: String,
        expectedState: String,
        summary: String,
        author: MutationAuthor,
        edits: List<WorkspaceDraftEdit<M>>,
        taskId: String? = null,
        editFailure: (Int, Exception) -> Exception = { _, failure -> failure },
        beforeCommit: (WorkspaceCapture<M>, WorkspaceDraft, M) -> Unit = { _, _, _ -> },
    ): WorkspaceCommit<M> = WorkspaceEditObservation.observe(expectedState, summary, taskId) {
        require(summary.isNotBlank()) { "History summary must not be blank" }
        val prepared = prepareDraft(projectId, expectedState, edits, editFailure)
        val changed = prepared.draft.auxiliary.takeIf { it != prepared.before.auxiliary }
        commitPrepared(projectId, expectedState, summary, author, prepared.draft.document, prepared.model, taskId, auxiliary = changed, observation = prepared.observation) { capture, next, committed ->
            beforeCommit(capture, WorkspaceDraft(next, changed ?: capture.auxiliary), committed)
        }
    }

    suspend fun prepareDraft(
        projectId: String, expectedState: String, edits: List<WorkspaceDraftEdit<M>>,
        editFailure: (Int, Exception) -> Exception = { _, failure -> failure },
        validateEdit: (Int, WorkspaceDocument, M, WorkspaceDocument, M) -> Unit = { _, _, _, _, _ -> },
    ): WorkspacePreparedDraft<M> {
        require(edits.size in 1..128) { "Use 1..128 edits" }
        val before = synchronized(lock) {
            checkState(expectedState)
            capture().also { require(it.projectId == projectId) { "Operation targets another project" } }
        }
        val observation = WorkspaceEditObservation.current()?.also { it.bind(before) }
        var document = before.document
        var auxiliary = before.auxiliary
        var model = before.model
        var revision = before.revision
        for ((index, edit) in edits.withIndex()) {
            currentCoroutineContext().ensureActive()
            try {
                val candidate = edit.apply(WorkspaceDraft(document, auxiliary), model)
                val nextRevision = WorkspaceRevisions.of(candidate.document)
                val previousModel = model
                if (nextRevision != revision) {
                    // Later commands must observe the rig produced by earlier commands in this draft. Reference images
                    // are view data no build reads: moving one keeps the model.
                    model = if (onlyReferenceImagesChanged(document, candidate.document)) model
                        else if (observation == null) rebuildFrom?.invoke(candidate.document, model) ?: rebuild(candidate.document)
                        else observation.build(nextRevision, model) {
                            rebuildFrom?.invoke(candidate.document, model) ?: rebuild(candidate.document)
                        }
                    validateEdit(index, document, previousModel, candidate.document, model)
                    document = adopted(candidate.document, model)
                    revision = if (document === candidate.document) nextRevision else WorkspaceRevisions.of(document)
                }
                auxiliary = adoptedAuxiliary(previousModel, model, candidate.auxiliary)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { throw editFailure(index, failure) }
        }
        currentCoroutineContext().ensureActive()
        return WorkspacePreparedDraft(before, WorkspaceDraft(document, auxiliary), model, observation)
    }

    /** The desktop adapter may prepare a model with incremental algorithms before entering this CAS. */
    fun commitPrepared(
        projectId: String, expectedState: String, summary: String, author: MutationAuthor,
        document: WorkspaceDocument, model: M, taskId: String? = null, checkpoint: Boolean = false,
        auxiliary: JsonObject? = null,
        observation: WorkspaceEditObservation.Trace? = null,
        beforeCommit: (WorkspaceCapture<M>, WorkspaceDocument, M) -> Unit = { _, _, _ -> },
    ): WorkspaceCommit<M> {
        require(summary.isNotBlank()) { "History summary must not be blank" }
        val before = synchronized(lock) { checkState(expectedState); capture() }
        require(before.projectId == projectId) { "Operation targets another project" }
        val document = adopted(document, model)
        // Prepared drafts already migrated after each member; doing it again would reset a newly created
        // axis to the final default instead of retaining the value the earlier member introduced.
        val auxiliary = auxiliary ?: adoptedAuxiliary(before.model, model, before.auxiliary)
        val revision = WorkspaceRevisions.of(document)
        val documentChanged = checkpoint || revision != before.revision
        val result = commitModel(model) {
            checkState(expectedState)
            if (!documentChanged && auxiliary == before.auxiliary) return@commitModel WorkspaceCommit(before, false)
            // Projection validation is atomic and must fail before touching the authoritative history.
            beforeCommit(before, document, model)
            beforePublish?.invoke()
            val head = if (documentChanged) {
                val activeTree = requireNotNull(tree)
                if (checkpoint) activeTree.commitMilestone(before.historyHead, document, revision, revision, summary, author.historyActor, taskId)
                else activeTree.commit(before.historyHead, document, revision, revision, summary, author.historyActor, taskId)
            } else requireNotNull(tree).head()
            version++
            WorkspaceCommit(publish(before.copy(state = token(), historyHead = head.node.id, revision = head.node.revisionId,
                document = document, model = model, auxiliary = auxiliary, dirty = true,
                observation = observation?.published(token(), head.node.revisionId))), true).also { notifyCommitted() }
        }
        if (!result.applied) observation?.unchanged()
        return result
    }

    suspend fun checkout(projectId: String, expectedState: String, nodeId: String,
                         beforeCommit: (WorkspaceCapture<M>, WorkspaceDocument, M) -> Unit = { _, _, _ -> }): WorkspaceCapture<M> {
        val (before, selection) = synchronized(lock) {
            checkState(expectedState)
            val capture = capture()
            require(capture.projectId == projectId) { "Operation targets another project" }
            capture to requireNotNull(tree).resolveRef(nodeId)
        }
        val targetId = selection.node.id
        if (targetId == before.historyHead) {
            return synchronized(lock) {
                checkState(expectedState)
                val result = requireNotNull(tree).checkoutRef(nodeId)
                if (!result.moved) before
                else publish(before).also { notifyCommitted() }
            }
        }
        val model = rebuild(selection.snapshot)
        currentCoroutineContext().ensureActive()
        return commitModel(model) {
            checkState(expectedState)
            beforeCommit(before, selection.snapshot, model)
            requireNotNull(tree).checkoutRef(nodeId)
            version++
            publish(before.copy(state = token(), historyHead = targetId, revision = selection.node.revisionId,
                document = selection.snapshot, model = model,
                auxiliary = adoptedAuxiliary(before.model, model, before.auxiliary), dirty = true)).also { notifyCommitted() }
        }
    }

    fun refs(): HistoryRefsState = synchronized(lock) {
        requireNotNull(tree) { "No workspace is loaded" }.refsState()
    }

    fun historyLog(
        ref: String = "HEAD",
        limit: Int = 50,
        since: Instant? = null,
        includeAllBranches: Boolean = false,
    ): Pair<WorkspaceCapture<M>, Pair<HistoryRefsState, List<HistoryLogEntry>>> = synchronized(lock) {
        val captured = capture()
        val activeTree = requireNotNull(tree)
        captured to (activeTree.refsState() to activeTree.log(ref, limit, since, includeAllBranches))
    }

    fun historyDiff(fromRef: String, toRef: String): HistoryDiffResult<WorkspaceDocumentDiff> {
        // Resolve metadata under lock; decode lazy v3 snapshots and diff outside the runtime lock.
        val plan = synchronized(lock) {
            val activeTree = requireNotNull(tree) { "No workspace is loaded" }
            activeTree.planDiff(fromRef, toRef)
        }
        val delta = if (plan.identical) WorkspaceDocumentDiff.Empty
        else WorkspaceDocumentDiff.compare(plan.fromSelection.snapshot, plan.toSelection.snapshot)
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

    fun historyBranch(
        projectId: String,
        action: String,
        name: String?,
        newName: String?,
        targetRef: String,
        force: Boolean,
        author: MutationAuthor,
    ): Pair<WorkspaceCapture<M>, Pair<String?, List<HistoryBranch>>> = synchronized(lock) {
        val captured = capture()
        require(captured.projectId == projectId) { "Operation targets another project" }
        val activeTree = requireNotNull(tree)
        var changed: String? = null
        when (action) {
            "list" -> Unit
            "create" -> {
                val branchName = requireNotNull(name) { "Branch name is required for create" }
                changed = activeTree.createBranch(branchName, targetRef, author.historyActor).name
            }
            "rename" -> {
                val old = requireNotNull(name) { "Branch name is required for rename" }
                val renamed = requireNotNull(newName) { "new_name is required for rename" }
                changed = activeTree.renameBranch(old, renamed, author.historyActor).name
            }
            "delete" -> {
                val branchName = requireNotNull(name) { "Branch name is required for delete" }
                activeTree.deleteBranch(branchName, force, author.historyActor)
                changed = branchName
            }
            else -> throw IllegalArgumentException("Unsupported history_branch action: $action")
        }
        val published = if (changed != null) publish(captured).also { notifyCommitted() } else captured
        published to (changed to activeTree.branches())
    }

    fun historyTag(
        projectId: String,
        action: String,
        name: String?,
        targetRef: String,
        message: String,
        author: MutationAuthor,
    ): Pair<WorkspaceCapture<M>, Pair<String?, List<HistoryTag>>> = synchronized(lock) {
        val captured = capture()
        require(captured.projectId == projectId) { "Operation targets another project" }
        val activeTree = requireNotNull(tree)
        var changed: String? = null
        when (action) {
            "list" -> Unit
            "create" -> {
                val tagName = requireNotNull(name) { "Tag name is required for create" }
                changed = activeTree.createTag(tagName, targetRef, message, author.historyActor).name
            }
            "delete" -> {
                val tagName = requireNotNull(name) { "Tag name is required for delete" }
                changed = activeTree.deleteTag(tagName, author.historyActor).name
            }
            else -> throw IllegalArgumentException("Unsupported history_tag action: $action")
        }
        val published = if (changed != null) publish(captured).also { notifyCommitted() } else captured
        published to (changed to activeTree.tags())
    }

    suspend fun resetHistory(
        projectId: String,
        expectedState: String,
        targetRef: String,
        author: MutationAuthor,
        beforeCommit: (WorkspaceCapture<M>, WorkspaceDocument, M) -> Unit = { _, _, _ -> },
    ): Pair<WorkspaceCapture<M>, HistoryResetResult<WorkspaceDocument>> {
        val (before, selection) = synchronized(lock) {
            checkState(expectedState)
            val capture = capture()
            require(capture.projectId == projectId) { "Operation targets another project" }
            capture to requireNotNull(tree).resolveRef(targetRef)
        }
        if (selection.node.id == before.historyHead) {
            return synchronized(lock) {
                checkState(expectedState)
                val result = requireNotNull(tree).reset(targetRef, author.historyActor)
                before to result
            }
        }
        val model = rebuild(selection.snapshot)
        currentCoroutineContext().ensureActive()
        return commitModel(model) {
            checkState(expectedState)
            beforeCommit(before, selection.snapshot, model)
            val result = requireNotNull(tree).reset(targetRef, author.historyActor)
            version++
            val next = publish(
                before.copy(
                    state = token(),
                    historyHead = selection.node.id,
                    revision = selection.node.revisionId,
                    document = selection.snapshot,
                    model = model,
                    auxiliary = adoptedAuxiliary(before.model, model, before.auxiliary),
                    dirty = true,
                ),
            ).also { notifyCommitted() }
            next to result
        }
    }

    suspend fun squashHistory(
        projectId: String,
        expectedState: String,
        baseRef: String,
        tipRef: String,
        summary: String,
        author: MutationAuthor,
        beforeCommit: (WorkspaceCapture<M>, WorkspaceDocument, M) -> Unit = { _, _, _ -> },
    ): Pair<WorkspaceCapture<M>, HistorySquashResult<WorkspaceDocument>> = synchronized(lock) {
        checkState(expectedState)
        val before = capture()
        require(before.projectId == projectId) { "Operation targets another project" }
        val activeTree = requireNotNull(tree)
        // Validate refs and ancestry before calling beforeCommit or mutating the tree.
        val base = activeTree.resolveRef(baseRef)
        val tip = activeTree.resolveRef(tipRef)
        require(base.node.id != tip.node.id) { "Base and tip refs resolve to the same node: ${base.node.id}" }
        require(activeTree.mergeBase(base.node.id, tip.node.id) == base.node.id) {
            "Base ref '$baseRef' (${base.node.id}) is not an ancestor of '$tipRef' (${tip.node.id})"
        }
        val movesHead = tip.node.id == before.historyHead
        // Whether HEAD moves to a squashed copy of HEAD or stays untouched, HEAD's document and model are unchanged.
        if (movesHead) {
            beforeCommit(before, before.document, before.model)
        }
        val squashResult = activeTree.squash(
            baseRef = baseRef,
            tipRef = tipRef,
            summary = summary,
            actor = author.historyActor,
        )
        val headSel = activeTree.head()
        version++
        val next = publish(
            before.copy(
                state = token(),
                historyHead = headSel.node.id,
                revision = headSel.node.revisionId,
                dirty = true,
            ),
        ).also { notifyCommitted() }
        next to squashResult
    }

    fun squashColdHistory(
        projectId: String,
        hotKeepSteps: Int,
        summary: String,
        author: MutationAuthor,
        beforeCommit: (WorkspaceCapture<M>, WorkspaceDocument, M) -> Unit = { _, _, _ -> },
    ): Pair<WorkspaceCapture<M>, HistorySquashResult<WorkspaceDocument>?> = synchronized(lock) {
        val before = capture()
        require(before.projectId == projectId) { "Operation targets another project" }
        val activeTree = requireNotNull(tree)
        val squashResult = activeTree.squashColdHistory(
            hotKeepSteps = hotKeepSteps,
            summary = summary,
            actor = author.historyActor,
        ) ?: return@synchronized before to null
        val headSel = activeTree.head()
        beforeCommit(before, before.document, before.model)
        version++
        val next = publish(
            before.copy(
                state = token(),
                historyHead = headSel.node.id,
                revision = headSel.node.revisionId,
                dirty = true,
            ),
        ).also { notifyCommitted() }
        next to squashResult
    }

    suspend fun cherryPickHistory(
        projectId: String,
        expectedState: String,
        sourceRef: String,
        summary: String?,
        author: MutationAuthor,
        beforeCommit: (WorkspaceCapture<M>, WorkspaceDocument, M) -> Unit = { _, _, _ -> },
    ): Triple<WorkspaceCommit<M>, String, Int> {
        val (before, plan) = synchronized(lock) {
            checkState(expectedState)
            val capture = capture()
            require(capture.projectId == projectId) { "Operation targets another project" }
            capture to requireNotNull(tree).cherryPickPlan(sourceRef, "HEAD")
        }
        val applied = WorkspaceCherryPicker.apply(plan.sourceParent.snapshot, plan.source.snapshot, plan.target.snapshot)
        val candidateRevision = WorkspaceRevisions.of(applied.document)
        val model = if (candidateRevision == before.revision) before.model else rebuild(applied.document)
        currentCoroutineContext().ensureActive()
        val commitSummary = summary?.takeIf(String::isNotBlank) ?: "Cherry-pick: ${plan.source.node.summary}"
        val commit = commitPrepared(
            projectId = projectId,
            expectedState = expectedState,
            summary = commitSummary,
            author = author,
            document = applied.document,
            model = model,
            beforeCommit = beforeCommit,
        )
        return Triple(commit, plan.source.node.id, applied.replayedJournalEntries)
    }

    fun pruneHistory(
        projectId: String,
        hotKeepSteps: Int,
        reflogRetentionDays: Int,
        dryRun: Boolean,
    ): Pair<WorkspaceCapture<M>, Pair<HistoryGcResult, Set<String>>> = synchronized(lock) {
        val captured = capture()
        require(captured.projectId == projectId) { "Operation targets another project" }
        val activeTree = requireNotNull(tree)
        val result = activeTree.prune(hotKeepSteps = hotKeepSteps, reflogRetentionDays = reflogRetentionDays, dryRun = dryRun)
        val reachable = if (dryRun && result.prunedNodeIds.isNotEmpty()) {
            val pruned = result.prunedNodeIds.toHashSet()
            activeTree.nodes().mapNotNullTo(linkedSetOf()) { node -> node.id.takeIf { it !in pruned } }
        } else {
            activeTree.nodes().mapTo(linkedSetOf()) { it.id }
        }
        val published = if (!dryRun && (result.prunedNodeIds.isNotEmpty() || result.prunedReflogCount > 0)) {
            publish(captured).also { notifyCommitted() }
        } else captured
        published to (result to reachable)
    }

    fun pruneUnusedBranches(projectId: String, dryRun: Boolean, author: MutationAuthor): List<String> = synchronized(lock) {
        val captured = capture()
        require(captured.projectId == projectId) { "Operation targets another project" }
        val activeTree = requireNotNull(tree)
        val active = activeTree.activeBranch()
        val headId = activeTree.head().node.id
        val headAncestors = mutableSetOf<String>()
        var cursor: String? = headId
        val byId = activeTree.nodes().associateBy { it.id }
        while (cursor != null) {
            headAncestors.add(cursor)
            cursor = byId[cursor]?.parentId
        }
        val candidates = activeTree.branches()
            .filter { it.name != active && it.name != HistoryRefsState.DEFAULT_BRANCH && it.headNodeId in headAncestors }
            .map { it.name }
        if (!dryRun && candidates.isNotEmpty()) {
            for (name in candidates) {
                activeTree.deleteBranch(name, force = false, actor = author.historyActor)
            }
            publish(captured).also { notifyCommitted() }
        }
        candidates
    }

    /** Snapshots and history annotations are durable auxiliary data, not rig journal commands. */
    /** Re-evaluate process dependencies without rewriting the document, dirty bit or history. */
    suspend fun refreshModel(expectedState: String, build: suspend (WorkspaceDocument) -> M,
                             beforeCommit: (WorkspaceCapture<M>, M) -> Unit = { _, _ -> }): WorkspaceCapture<M> {
        val before = synchronized(lock) { checkState(expectedState); capture() }
        val model = build(before.document)
        currentCoroutineContext().ensureActive()
        return commitModel(model) {
            checkState(expectedState)
            beforeCommit(before, model)
            version++
            publish(before.copy(state = token(), model = model))
        }
    }

    fun updateAuxiliary(projectId: String, expectedState: String, auxiliary: JsonObject,
                        projectUnchanged: Boolean = false,
                        beforeCommit: (WorkspaceCapture<M>, JsonObject) -> Unit = { _, _ -> }): WorkspaceCapture<M> = synchronized(lock) {
        checkState(expectedState)
        val before = capture()
        require(before.projectId == projectId) { "Operation targets another project" }
        if (before.auxiliary == auxiliary) {
            if (projectUnchanged) beforeCommit(before, auxiliary)
            return@synchronized before
        }
        beforeCommit(before, auxiliary)
        version++
        publish(before.copy(state = token(), auxiliary = auxiliary, dirty = true)).also { notifyCommitted() }
    }

    private fun notifyCommitted() {
        // A failed host notification cannot roll back the authoritative commit.
        try { onCommitted(publishedRead) }
        catch (failure: Exception) {
            System.getLogger(WorkspaceRuntime::class.java.name).log(System.Logger.Level.WARNING, "Unable to schedule committed workspace persistence", failure)
        }
    }

    /** A save completing on an old capture cannot mark newer edits (or another project) clean. */
    fun saved(capturedState: String): Boolean = synchronized(lock) {
        val current = mutableState.value
        if (current.state != capturedState || current.capture == null) return@synchronized false
        publish(current.capture.copy(dirty = false))
        true
    }

    private fun checkState(expected: String) {
        val actual = mutableState.value.state
        if (expected != actual) throw WorkspaceConflict(expected, actual)
    }

    private fun adopted(document: WorkspaceDocument, model: M): WorkspaceDocument = document

    private fun adoptedAuxiliary(previous: M, next: M, auxiliary: JsonObject): JsonObject {
        val before = previous as? io.github.psd2live.core.RigPreviewModel ?: return auxiliary
        val after = next as? io.github.psd2live.core.RigPreviewModel ?: return auxiliary
        val beforeParams = before.rig.puppet.parameters
        val afterParams = after.rig.puppet.parameters
        val renamed = inferParameterRenames(beforeParams, afterParams)
        return PreviewSessions.migrate(beforeParams, afterParams, WorkspaceConvertedIds.auxiliary(auxiliary, renamed), renamed)
    }

    private fun inferParameterRenames(
        before: List<io.github.psd2live.rig.model.Parameter>,
        after: List<io.github.psd2live.rig.model.Parameter>,
    ): Map<String, String> {
        if (before === after || before.isEmpty() || after.isEmpty()) return emptyMap()
        val beforeIds = before.mapTo(HashSet()) { it.id.raw }
        val afterIds = after.mapTo(HashSet()) { it.id.raw }
        val removed = before.withIndex().filter { it.value.id.raw !in afterIds }
        val added = after.withIndex().filter { it.value.id.raw !in beforeIds }
        if (removed.isEmpty() || added.isEmpty()) return emptyMap()
        fun sameSpec(a: io.github.psd2live.rig.model.Parameter, b: io.github.psd2live.rig.model.Parameter): Boolean =
            a.name == b.name && a.min == b.min && a.max == b.max && a.default == b.default && a.kind == b.kind
        val renames = LinkedHashMap<String, String>()
        if (before.size == after.size && removed.size == added.size && removed.map { it.index } == added.map { it.index }) {
            for (i in removed.indices) {
                val b = removed[i].value
                val a = added[i].value
                if (sameSpec(b, a)) renames[b.id.raw] = a.id.raw
            }
            if (renames.isNotEmpty()) return renames
        }
        val usedAdded = HashSet<Int>()
        for ((_, b) in removed) {
            val matches = added.filter { it.index !in usedAdded && sameSpec(b, it.value) }
            if (matches.size == 1) {
                val match = matches.single()
                usedAdded += match.index
                renames[b.id.raw] = match.value.id.raw
            }
        }
        return renames
    }

    private fun <T> commitModel(model: M, action: () -> T): T = synchronized(lock) {
        val evaluation = (model as? io.github.psd2live.core.RigPreviewModel)?.modifierEvaluation
        if (evaluation == null) action() else io.github.psd2live.core.modifier.ModifierPluginStore.shared.withRevision(evaluation.plugins, action)
    }

    private fun token(): String = "$instanceId:$generation:$version"
    /** Host shutdown also releases caches when the immutable runtime capture remains readable. */
    fun releaseBuildCaches() = synchronized(lock) { releaseBuildCachesExcept(null) }

    private fun releaseBuildCachesExcept(retainedModel: M?) {
        val retained = (retainedModel as? io.github.psd2live.core.RigPreviewModel)?.modifierBuildOwner
        val released = buildCacheOwners.filter { it !== retained }
        buildCacheOwners.removeAll(released.toSet())
        released.forEach { it.close() }
    }

    private fun publish(capture: WorkspaceCapture<M>): WorkspaceCapture<M> = capture.let {
        // A later auxiliary edit, reload or unobserved commit cannot inherit another state's observation.
        val observation = it.observation?.takeIf { stamp -> stamp.state == it.state && stamp.revision == it.revision &&
            stamp.edit.loadingIdentity == it.loadingIdentity }
        if (observation === it.observation) it else it.copy(observation = observation)
    }.also {
        (it.model as? io.github.psd2live.core.RigPreviewModel)?.modifierBuildOwner?.let { owner ->
            owner.published = true
            buildCacheOwners.add(owner)
        }
        val next = WorkspaceRuntimeState(it.state, it)
        publishedRead = WorkspaceReadCapture(next, tree?.state(), tree?.refsState())
        mutableState.value = next
    }
}

/** Whether [after] differs from [before] only in its reference images, which no build of the model reads. */
internal fun onlyReferenceImagesChanged(before: WorkspaceDocument, after: WorkspaceDocument): Boolean =
    before.layout.references != after.layout.references &&
        before.copy(layout = before.layout.copy(references = after.layout.references)) == after
