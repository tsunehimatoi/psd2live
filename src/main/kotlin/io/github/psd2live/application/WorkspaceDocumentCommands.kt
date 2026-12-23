package io.github.psd2live.application

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.RigBuildProfile
import io.github.psd2live.core.GeometrySafetyEvaluator
import io.github.psd2live.core.GeometrySafetyRejectedException
import io.github.psd2live.core.GeometrySafetyReport
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.ProgressListener
import io.github.psd2live.core.modifier.BuiltinModifierPlugins
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.project.WorkspaceRevisions
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.PuppetModel

/** The same document command boundary is used by desktop batches and independent application hosts. */
internal class WorkspaceDocumentCommands(private val runtime: WorkspaceRuntime<RigPreviewModel>,
                                         private val simulationWork: WorkspaceSimulationWork = WorkspaceSimulationWork.Direct,
                                         private val physicsWork: WorkspacePhysicsWork = WorkspacePhysicsWork.Direct,
                                         private val rasterWork: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
                                         private val assetResources: ((WorkspaceCapture<RigPreviewModel>) -> WorkspaceAssetWorkflow)? = null) {
    private val previews = WorkspacePreviewBuilder()
    suspend fun execute(projectId: String, state: String, summary: String, edits: List<WorkspaceDocumentOperation>,
                        author: MutationAuthor, taskId: String? = null,
                        poses: (Map<String, WorkspacePose>) -> Unit = {},
                        beforeCommit: (WorkspaceCapture<RigPreviewModel>, WorkspaceDocument, RigPreviewModel) -> Unit = { _, _, _ -> }): WorkspaceCommit<RigPreviewModel> = WorkspaceEditObservation.observe(state, summary, taskId) {
        require(edits.size in 1..128) { "Use 1..128 edits" }
        require(edits.all { it.operation in WorkspaceDocumentEdits.supported || it.operation == "modifier_rebind" }) { "Batch contains an unsupported document operation" }
        val (before, resources) = runtime.withCapture { capture ->
            if (capture.state != state) throw WorkspaceConflict(state, capture.state)
            require(capture.projectId == projectId) { "Operation targets another project" }
            capture to if (edits.any { it.operation in WorkspaceAssetLayerEdits.supported && it.operation != "layer_finalize_placement" })
                requireNotNull(assetResources) { "Asset resources are required" }.invoke(capture) else null
        }
        val context = currentCoroutineContext()
        val batch = context[WorkspaceBatchJobExecution]
        require(batch == null || batch.edits == edits) { "A nested document command cannot replace the active batch" }
        val preparedBatch = RigBuildProfile.stage("document edit: prepare candidate") {
            prepareBatch(projectId, state, edits, resources)
        }
        val prepared = preparedBatch.prepared
        val geometry = RigBuildProfile.stage("document edit: validate geometry") { checkGeometry(prepared) }
        if (!geometry.safe) throw GeometrySafetyRejectedException(geometry)
        val diagnostics = geometry.takeIf { it.affectedTargets.isNotEmpty() }?.toJson()
        val result = runtime.commitPrepared(projectId, state, summary, author, prepared.draft.document, prepared.model,
            taskId = taskId, observation = prepared.observation, auxiliary = prepared.draft.auxiliary.takeIf { it != prepared.before.auxiliary },
            beforeCommit = { captured, document, model ->
                batch?.committing()
                beforeCommit(captured, document, model)
                changedPoses(captured, prepared.draft, model).takeIf { it.isNotEmpty() }?.let(poses)
            }).copy(geometryDiagnostics = diagnostics)
        // No suspension between the authoritative CAS and retaining its complete public result.
        batch?.committed(mutationResult(before, result, summary, preparedBatch.resolvedEdits))
        result
    }

    /** Same candidate preparation, variable resolution, rebuild and geometry check as commit, without publishing state or history. */
    suspend fun dryRunBatch(projectId: String, state: String, edits: List<WorkspaceDocumentOperation>): JsonObject {
        require(edits.size in 1..128) { "Use 1..128 edits" }
        require(edits.all { it.operation in WorkspaceDocumentEdits.supported || it.operation == "modifier_rebind" }) { "Batch contains an unsupported document operation" }
        val (_, resources) = runtime.withCapture { capture ->
            if (capture.state != state) throw WorkspaceConflict(state, capture.state)
            require(capture.projectId == projectId) { "Operation targets another project" }
            capture to if (edits.any { it.operation in WorkspaceAssetLayerEdits.supported && it.operation != "layer_finalize_placement" })
                requireNotNull(assetResources) { "Asset resources are required" }.invoke(capture) else null
        }
        val preparedBatch = prepareBatch(projectId, state, edits, resources)
        val prepared = preparedBatch.prepared
        try {
            val geometry = checkGeometry(prepared)
            val before = prepared.before
            val candidateRevision = WorkspaceRevisions.of(prepared.draft.document)
            val wouldChange = candidateRevision != before.revision
            val changed = if (!wouldChange) emptyList() else preparedBatch.stepResults.flatMap { it.changed }.distinct()
            val hasTexture = preparedBatch.resolvedEdits.any { it.operation in WorkspaceTextureEdits.supported }
            return buildJsonObject {
                put("project_id", before.projectId)
                put("state", before.state)
                put("previous_state", before.state)
                put("history_node_id", before.historyHead)
                put("revision", before.revision)
                put("candidate_revision", candidateRevision)
                put("dry_run", true)
                put("applied", false)
                put("would_change", wouldChange)
                put("edit_count", edits.size)
                put("created", JsonArray(preparedBatch.created.map(::JsonPrimitive)))
                put("changed", JsonArray(changed.map(::JsonPrimitive)))
                put("step_results", JsonArray(preparedBatch.stepResults.map(WorkspaceBatchStepResult::toJson)))
                if (geometry.affectedTargets.isNotEmpty() || !geometry.safe) {
                    put("geometry_diagnostics", geometry.toJson())
                }
                if (hasTexture) {
                    put("atlas_fit", prepared.model.atlas.fit)
                    put("notices", JsonArray(atlasBudgetNotices(prepared.model.atlas, prepared.model.config.effectiveAtlasBudget(),
                        prepared.draft.document.textureOverrides).map(::JsonPrimitive)))
                }
            }
        } finally {
            prepared.model.modifierBuildOwner?.takeUnless { it.published }?.close()
        }
    }

    /** Same preparation and gate as commit, without projection, CAS, history or resource publication. */
    suspend fun preview(projectId: String, state: String, edits: List<WorkspaceDocumentOperation>): JsonObject {
        require(edits.all { it.operation in WorkspaceGeometrySafety.operations }) { "Preview supports geometry authoring operations only" }
        require(edits.filter { it.operation == WorkspaceMaterialEdits.PLACE }.all(WorkspaceMaterialEdits::targetedPlacement)) {
            "Placement preview requires parent_deformer_id or anchor_layer_id"
        }
        require(edits.filter { it.operation in setOf("canvas_warp", "canvas_rotation", "canvas_glue") }
            .all { !it.request["id"]?.jsonPrimitive?.contentOrNull.isNullOrBlank() }) { "Preview creation requires an explicit id; reuse it when committing" }
        val prepared = prepare(projectId, state, edits, null)
        return try {
            val report = checkGeometry(prepared)
            val before = prepared.before
            val revision = WorkspaceRevisions.of(prepared.draft.document)
            val wouldChange = revision != before.revision
            buildJsonObject {
                put("project_id", JsonPrimitive(before.projectId))
                put("state", JsonPrimitive(before.state))
                put("history_node_id", JsonPrimitive(before.historyHead))
                put("revision", JsonPrimitive(before.revision))
                put("candidate_revision", JsonPrimitive(revision))
                put("dry_run", JsonPrimitive(true))
                put("would_change", JsonPrimitive(wouldChange))
                put("would_commit", JsonPrimitive(wouldChange && report.safe))
                put("changed", JsonArray(createdObjectIds(before.model.rig.puppet, prepared.model.rig.puppet).map(::JsonPrimitive)))
                put("diagnostics", report.toJson())
            }
        } finally {
            prepared.model.modifierBuildOwner?.takeUnless { it.published }?.close()
        }
    }

    /**
     * A regeneration's dry run: the same candidate preparation and rebuild as commit, without publishing anything. Reports
     * the checkpoints the commit would add to the journal - a merge of what the generators make now onto the user's rig
     * ([io.github.psd2live.core.RigRegenerationCheckpoint]) with what did not carry over cleanly, or the authored rig
     * checkpointed before new entries - and the objects the candidate adds and removes.
     */
    suspend fun previewRegeneration(projectId: String, state: String, edits: List<WorkspaceDocumentOperation>): JsonObject {
        require(edits.size in 1..128) { "Use 1..128 edits" }
        require(edits.all { it.operation in WorkspaceDocumentEdits.supported && it.operation !in WorkspaceAssetLayerEdits.supported }) {
            "Regeneration preview supports document operations other than asset layer placement" }
        val prepared = prepare(projectId, state, edits, null)
        val before = prepared.before
        return try {
            runInterruptible(Dispatchers.Default) {
                val revision = WorkspaceRevisions.of(prepared.draft.document)
                val wouldChange = revision != before.revision
                val earlier = before.model.config.rigEdits.authoringJournal
                val journal = prepared.model.config.rigEdits.authoringJournal
                val boundary = (0 until minOf(earlier.size, journal.size)).firstOrNull { earlier[it] !== journal[it] && earlier[it] != journal[it] }
                    ?: minOf(earlier.size, journal.size)
                val authored by lazy { before.model.authored }
                buildJsonObject {
                    put("project_id", JsonPrimitive(before.projectId))
                    put("state", JsonPrimitive(before.state))
                    put("history_node_id", JsonPrimitive(before.historyHead))
                    put("revision", JsonPrimitive(before.revision))
                    put("candidate_revision", JsonPrimitive(revision))
                    put("dry_run", JsonPrimitive(true))
                    put("would_change", JsonPrimitive(wouldChange))
                    put("checkpoints", JsonArray((boundary until journal.size).filter { io.github.psd2live.core.RigCheckpoint.isRecord(journal[it]) }.map { index ->
                        val record = journal[index]
                        val key = io.github.psd2live.core.RigCheckpoint.decode(record).bindingKey
                        // The authored rig the edit started from, stored unchanged, is a checkpoint before new entries.
                        val materialized = io.github.psd2live.core.MaterializedRigCodec.index(authored, key) == record["authored"]
                        buildJsonObject {
                            put("index", JsonPrimitive(index))
                            put("kind", JsonPrimitive(if (materialized) "materialized" else "regeneration"))
                            put("issues", WorkspaceGenerationUpdate.issues(io.github.psd2live.core.RigCheckpoint.issues(record)))
                        }
                    }))
                    put("added", JsonArray(createdObjectIds(before.model.rig.puppet, prepared.model.rig.puppet).map(::JsonPrimitive)))
                    put("removed", JsonArray(createdObjectIds(prepared.model.rig.puppet, before.model.rig.puppet).map(::JsonPrimitive)))
                    prepared.model.rig.modifierReport?.get("entries")?.let { put("modifiers", it) }
                }
            }
        } finally {
            prepared.model.modifierBuildOwner?.takeUnless { it.published }?.close()
        }
    }

    /** Rebuilds the static rig for a style sample without preparing playback or publishing a document draft. */
    suspend fun <T> renderTurnStyle(projectId: String, state: String, operation: WorkspaceDocumentOperation,
                                   render: suspend (RigPreviewModel) -> T): T {
        val before = runtime.withCapture {
            if (it.state != state) throw WorkspaceConflict(state, it.state)
            require(it.projectId == projectId) { "Operation targets another project" }
            it
        }
        val model = when (operation.operation) {
            "modifier_update" -> buildTurnStyleStack(before.document, before.model, operation.request)
            "settings_update" -> {
                val builder = WorkspacePreviewBuilder(deferRuntimeBundles = true)
                val document = runInterruptible(Dispatchers.Default) {
                    val settings = WorkspaceSettingsIntent.parse(before.document, before.model, operation.request.getValue("changes").jsonObject).settings
                    val overlay = before.document.rigEdits
                    before.document.copy(settings = settings, rigEdits = overlay.copy(simEdits = overlay.simEdits.map { it.copy(enabled = false) }))
                }
                builder.build(builder.normalizeMeshEdits(document, before.model), before.model)
            }
            else -> error("Unsupported turn style edit: ${operation.operation}")
        }
        try {
            if (operation.operation == "modifier_update") {
                val id = operation.request.getValue("id").jsonPrimitive.content
                val entry = model.modifierEvaluation?.entries?.firstOrNull { it.instance.id == id }
                require(entry?.status == ModifierStatus.ACTIVE) { entry?.error ?: "Modifier $id is inactive" }
            }
            return render(model)
        } finally {
            model.modifierBuildOwner?.takeUnless { it.published }?.close()
        }
    }

    private class PreparedBatch(
        val prepared: WorkspacePreparedDraft<RigPreviewModel>,
        val resolvedEdits: List<WorkspaceDocumentOperation>,
        val stepResults: List<WorkspaceBatchStepResult>,
        val created: List<String>,
    )

    private suspend fun prepare(projectId: String, state: String, edits: List<WorkspaceDocumentOperation>,
                                resources: WorkspaceAssetWorkflow?): WorkspacePreparedDraft<RigPreviewModel> =
        prepareBatch(projectId, state, edits, resources).prepared

    private suspend fun prepareBatch(projectId: String, state: String, edits: List<WorkspaceDocumentOperation>,
                                     resources: WorkspaceAssetWorkflow?): PreparedBatch {
        WorkspaceBatchVariables.validateAliases(edits)
        val context = currentCoroutineContext()
        val batch = context[WorkspaceBatchJobExecution]
        val draftInputs = WorkspaceModifierDraftInputs()
        val resolvedEdits = arrayOfNulls<WorkspaceDocumentOperation>(edits.size)
        val stepResults = arrayOfNulls<WorkspaceBatchStepResult>(edits.size)
        val aliases = HashMap<String, WorkspaceBatchStepResult>()
        val draftEdits = edits.mapIndexed { index, rawOperation ->
            WorkspaceDraftEdit<RigPreviewModel> { draft, model ->
                draftInputs.pipeline = null
                batch?.preparing(index)
                val priorSteps = (0 until index).mapNotNull { stepResults[it] }
                val resolvedRequest = WorkspaceBatchVariables.resolveRequest(index, rawOperation, priorSteps, aliases)
                val operation = rawOperation.copy(request = resolvedRequest)
                resolvedEdits[index] = operation
                val noopStep = WorkspaceBatchStepResult(
                    index = index,
                    alias = operation.alias,
                    operation = operation.operation,
                    applied = false,
                    created = emptyList(),
                    changed = emptyList(),
                    notices = emptyList(),
                    primaryTarget = inferRequestTarget(operation),
                )
                stepResults[index] = noopStep
                operation.alias?.let { aliases[it] = noopStep }
                if (operation.operation == "settings_update") {
                    // Settings also release authored poses; both stay in this member's private candidate.
                    val next = runInterruptible(Dispatchers.Default) {
                        WorkspaceSettingsIntent.parse(draft.document, model, operation.request.getValue("changes").jsonObject).apply(draft, model)
                    }
                    return@WorkspaceDraftEdit next.copy(document = normalizeCandidate(next.document, model))
                }
                val document = draft.document
                val candidate = runInterruptible(Dispatchers.Default) { WorkspaceDocumentEdits.apply(operation, document, model, simulationWork.cancellable(context) { id, value ->
                    batch?.baking(index, id, value) ?: context[WorkspaceJobContext]?.progress(0.1f + 0.75f * value, "Baking simulation $id")
                }, physicsWork.cancellable(context) { id, fraction ->
                    batch?.fitting(index, id, fraction) ?: context[WorkspaceJobContext]?.progress(0.1f + 0.65f * fraction, "Fitting physics $id")
                }, rasterWork.cancellable(context) { fraction, message ->
                    batch?.painting(index, fraction, message) ?: context[WorkspaceJobContext]?.progress(0.05f + 0.75f * fraction, message)
                }, resources, draftInputs) }
                val paintOnly = operation.operation == "vertex_group_paint" && operation.request["auto_bake"]?.jsonPrimitive?.boolean != true
                val bonePaint = paintOnly && document.rigEdits.skeleton != candidate.rigEdits.skeleton
                val skipSimulationBake = (paintOnly && !bonePaint) || operation.operation in WorkspaceModifierEdits.supported ||
                    operation.operation == "modifier_rebind" ||
                    (!bonePaint && (WorkspaceMeshPointEdits.simulationInputsUnchanged(document, candidate) ||
                        WorkspaceModifierSimulation.inputsUnchanged(document, candidate)))
                draft.copy(document = if (skipSimulationBake) previews.normalizeMeshEdits(candidate, model)
                    else normalizeCandidate(candidate, model, retainPaintBake = bonePaint))
            }
        }
        val prepared = withContext(draftInputs) {
            runtime.prepareDraft(projectId, state, draftEdits,
                editFailure = { index, failure ->
                    if (failure is WorkspaceBatchEditException) failure
                    else {
                        val field = when (failure) {
                            is WorkspaceValidationException -> failure.fieldPath
                            is WorkspaceRequestValidationException -> failure.fieldPath
                            else -> null
                        }
                        WorkspaceBatchEditException(index, edits[index].operation, failure, alias = edits[index].alias, field = field)
                    }
                },
                validateEdit = { index, before, previousModel, candidate, model ->
                    val edit = resolvedEdits[index] ?: edits[index]
                    try {
                        if (edit.operation == WorkspaceModifierUpgrade.OPERATION) WorkspaceModifierUpgrade.validateUpgrade(
                            before,
                            previousModel,
                            candidate,
                            model,
                            isUpgradeAll = edit.request["upgrade_all"]?.jsonPrimitive?.booleanOrNull == true,
                        )
                        if (WorkspaceMaterialEdits.targetedPlacement(edit)) WorkspaceMaterialEdits.validatePlacement(edit, before, candidate, model)
                        else WorkspaceAssetLayerEdits.validatePlacement(edit, before, previousModel, candidate, model)
                    } catch (failure: Exception) {
                        model.modifierBuildOwner?.takeUnless { it.published }?.close()
                        throw failure
                    }
                    val stepCreated = stepCreatedObjectIds(before, previousModel.rig.puppet, candidate, model.rig.puppet)
                    val stepChanged = stepChangedObjectIds(before, previousModel.rig.puppet, candidate, model.rig.puppet, edit, stepCreated)
                    val outcome = WorkspaceBatchStepResult(
                        index = index,
                        alias = edit.alias,
                        operation = edit.operation,
                        applied = true,
                        created = stepCreated,
                        changed = stepChanged,
                        notices = emptyList(),
                        primaryTarget = stepCreated.firstOrNull() ?: inferRequestTarget(edit) ?: stepChanged.firstOrNull(),
                    )
                    stepResults[index] = outcome
                    edit.alias?.let { aliases[it] = outcome }
                })
        }
        val finalResolved = edits.indices.map { resolvedEdits[it] ?: edits[it] }
        runInterruptible(Dispatchers.Default) {
            WorkspaceAssetLayerEdits.validate(prepared.before.document, prepared.draft.document, prepared.model)
            try {
                WorkspaceModifierEdits.validateAppliedContent(prepared.before.model, prepared.model)
                val strokeOp = finalResolved.singleOrNull()?.takeIf { it.operation in WorkspaceCanvasDeformEdits.supported }
                if (strokeOp != null) {
                    val stage = strokeOp.request[io.github.psd2live.core.GeometryEditStages.FIELD]?.jsonPrimitive?.contentOrNull ?: "auto"
                    val targets = strokeOp.request["stroke"]?.jsonObject?.get("targets")?.jsonArray.orEmpty().mapNotNull { raw ->
                        val handle = raw.jsonObject["target"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                        val kind = handle.substringBefore(':', "")
                        val id = handle.substringAfter(':', "")
                        if (kind.isEmpty() || id.isEmpty()) null else buildJsonObject {
                            put("op", "canvas_geometry"); put("kind", kind); put("id", id)
                            put(io.github.psd2live.core.GeometryEditStages.FIELD, stage)
                        }
                    }
                    WorkspaceModifierEdits.validateDeformCommit(prepared.before.document, prepared.before.model,
                        prepared.draft.document, prepared.model, JsonArray(targets))
                }
            } catch (failure: IllegalArgumentException) {
                val index = finalResolved.lastIndex
                throw WorkspaceBatchEditException(index, finalResolved[index].operation, failure, alias = finalResolved[index].alias)
            }
            // Tile moves and densities land on their spots or not at all, as the same single commands do; a batch that
            // also lays the atlas out anew (budget, packing, new pixels) places tiles by its own rule.
            val operations = finalResolved.mapTo(HashSet()) { it.operation }
            if (operations.any { it in WorkspaceTextureEdits.placementEdits } && operations.none { it in WorkspaceTextureEdits.relayoutEdits })
                WorkspaceTextureEdits.requireKept(prepared.before.document, prepared.before.model, prepared.draft.document, prepared.model)
        }
        val finalSteps = edits.indices.map { idx ->
            stepResults[idx] ?: WorkspaceBatchStepResult(idx, edits[idx].alias, edits[idx].operation, false, emptyList(), emptyList())
        }
        val batchCreated = stepCreatedObjectIds(prepared.before.document, prepared.before.model.rig.puppet, prepared.draft.document, prepared.model.rig.puppet)
        batch?.recordSteps(finalSteps, batchCreated)
        return PreparedBatch(prepared, finalResolved, finalSteps, batchCreated)
    }

    private suspend fun normalizeCandidate(document: WorkspaceDocument, model: RigPreviewModel, retainPaintBake: Boolean = false): WorkspaceDocument {
        val work = rasterWork.cancellable(currentCoroutineContext())
        val draft = currentCoroutineContext()[WorkspaceModifierDraftInputs]
        val normalized = previews.normalizeMeshEdits(document, model)
        return runInterruptible(Dispatchers.Default) {
            // Reuse the captured source and modifier prefix caches whenever the source artwork is unchanged.
            val previous = model.takeIf { normalized.source == it.analysis.source }
            WorkspaceModifierSimulation.prepare(normalized, work, evaluated = previous, draft = draft, retainPaintBake = retainPaintBake)
        }
    }

    private suspend fun checkGeometry(prepared: WorkspacePreparedDraft<RigPreviewModel>): GeometrySafetyReport =
        runInterruptible(Dispatchers.Default) {
            if (WorkspaceGeometrySafety.changed(prepared.before.document, prepared.draft.document))
                GeometrySafetyEvaluator.evaluate(prepared.before.model.rig.puppet, prepared.model.rig.puppet, blockFoldovers = false,
                    scope = WorkspaceGeometrySafety.scope(prepared.before.document, prepared.draft.document))
            else GeometrySafetyReport.noGeometryChange()
        }

    /** Materialized GUI gestures and public authoring operations use this same isolated journal draft. */
    suspend fun executeJournal(projectId: String, state: String, summary: String, edits: JsonArray,
                               author: MutationAuthor,
                               beforeCommit: (WorkspaceCapture<RigPreviewModel>, WorkspaceDocument, RigPreviewModel) -> Unit = { _, _, _ -> }): WorkspaceCommit<RigPreviewModel> =
        executeCandidate(projectId, state, summary, author,
            mutation = { document, model -> WorkspaceDocumentEdits.journal(document, model, edits) },
            beforeCommit = beforeCommit,
            validate = { beforeDoc, beforeModel, afterDoc, afterModel ->
                WorkspaceModifierEdits.validateDeformCommit(beforeDoc, beforeModel, afterDoc, afterModel, edits)
            })

    /** Internal typed commands also use the same candidate/rebuild/CAS boundary as public batches. */
    suspend fun executeCandidate(projectId: String, state: String, summary: String, author: MutationAuthor,
                                 taskId: String? = null,
                                 mutation: (WorkspaceDocument, RigPreviewModel) -> WorkspaceDocument,
                                 beforeCommit: (WorkspaceCapture<RigPreviewModel>, WorkspaceDocument, RigPreviewModel) -> Unit = { _, _, _ -> },
                                 validate: (WorkspaceDocument, RigPreviewModel, WorkspaceDocument, RigPreviewModel) -> Unit = { _, _, _, _ -> }): WorkspaceCommit<RigPreviewModel> = WorkspaceEditObservation.observe(state, summary, taskId) {
        val draftInputs = WorkspaceModifierDraftInputs()
        val prepared = withContext(draftInputs) {
            runtime.prepareDraft(projectId, state, listOf(WorkspaceDraftEdit { draft, model ->
                draftInputs.pipeline = null
                val candidate = runInterruptible(Dispatchers.Default) { mutation(draft.document, model) }
                val skipSim = WorkspaceMeshPointEdits.simulationInputsUnchanged(draft.document, candidate) ||
                    WorkspaceModifierSimulation.inputsUnchanged(draft.document, candidate)
                draft.copy(document = if (skipSim) previews.normalizeMeshEdits(candidate, model)
                    else normalizeCandidate(candidate, model))
            }))
        }
        // The candidate's own build, checked before anything is published.
        WorkspaceModifierEdits.validateAppliedContent(prepared.before.model, prepared.model)
        runInterruptible(Dispatchers.Default) { validate(prepared.before.document, prepared.before.model, prepared.draft.document, prepared.model) }
        val geometry = checkGeometry(prepared)
        if (!geometry.safe) throw GeometrySafetyRejectedException(geometry)
        val diagnostics = geometry.takeIf { it.affectedTargets.isNotEmpty() }?.toJson()
        runtime.commitPrepared(projectId, state, summary, author, prepared.draft.document, prepared.model,
            taskId = taskId, observation = prepared.observation, auxiliary = prepared.draft.auxiliary, beforeCommit = beforeCommit).copy(geometryDiagnostics = diagnostics)
    }

    /** Settings commands that may release authored poses; other generation inputs keep [executeCandidate]. */
    suspend fun executeSettings(projectId: String, state: String, summary: String, author: MutationAuthor,
                                changes: JsonObject,
                                poses: (Map<String, WorkspacePose>) -> Unit = {},
                                beforeCommit: (WorkspaceCapture<RigPreviewModel>, WorkspaceDocument, RigPreviewModel) -> Unit = { _, _, _ -> }): WorkspaceCommit<RigPreviewModel> =
        runtime.executeDraft(projectId, state, summary, author, listOf(WorkspaceDraftEdit { draft, model ->
            val next = runInterruptible(Dispatchers.Default) { WorkspaceSettingsIntent.parse(draft.document, model, changes).apply(draft, model) }
            next.copy(document = normalizeCandidate(next.document, model))
        })) { captured, draft, model ->
            WorkspaceModifierEdits.validateAppliedContent(captured.model, model)
            beforeCommit(captured, draft.document, model)
            changedPoses(captured, draft, model).takeIf { it.isNotEmpty() }?.let(poses)
        }

    companion object {
        internal suspend fun buildTurnStyleStack(document: WorkspaceDocument, current: RigPreviewModel, request: JsonObject, shareOwner: Boolean = true): RigPreviewModel {
            val context = currentCoroutineContext()
            return runInterruptible(Dispatchers.Default) {
                val overlay = document.rigEdits
                val stack = WorkspaceModifierEdits.updateConfiguration(
                    RigModifierStack.fromJson(requireNotNull(overlay.modifierStack)), request, current)
                // Applied patches are authored geometry. Only live playback stages are omitted from the render stack.
                val skipped = stack.instances.filter { it.type in playbackModifierTypes && it.id !in stack.appliedNodes }
                    .mapTo(HashSet()) { it.id }
                val staticStack = if (skipped.isEmpty()) stack else stack.copy(
                    instances = stack.instances.filterNot { it.id in skipped },
                    overrides = stack.overrides - skipped,
                    initializationFailures = stack.initializationFailures - skipped,
                    retryRevisions = stack.retryRevisions - skipped,
                    organization = null,
                )
                val pipeline = PSD2LivePipeline().apply {
                    deferRuntimeBundles = true
                    reuseModifierInputs(current, shareOwner)
                }
                val config = current.config.copy(rigEdits = overlay.copy(modifierStack = staticStack.toJson()))
                val model = pipeline.buildPreview(document.source, config,
                    ProgressListener { _, _ -> context.ensureActive() }, current.atlas)
                WorkspaceReferenceMeshes.sketched(model, document)
            }
        }

        private val playbackModifierTypes by lazy {
            val aliases = setOf("simulation", "physics", "motion")
            aliases + aliases.flatMap { type ->
                BuiltinModifierPlugins.entry(type, 1)?.artifact?.manifest?.algorithms.orEmpty().map { it.type }
            }
        }
        /** The authored poses a commit changes, read against the committed model as every later reader will. */
        fun changedPoses(before: WorkspaceCapture<RigPreviewModel>, draft: WorkspaceDraft, model: RigPreviewModel): Map<String, WorkspacePose> {
            val records = draft.auxiliary["posesByWorkspace"]?.jsonObject.orEmpty()
            if (records == before.auxiliary["posesByWorkspace"]?.jsonObject.orEmpty()) return emptyMap()
            return records.keys.filter { records[it] != before.auxiliary["posesByWorkspace"]?.jsonObject?.get(it) }
                .associateWith { PreviewSessions.read(model.rig.puppet.parameters, draft.auxiliary, it) }
        }

        fun mutationResult(before: WorkspaceCapture<RigPreviewModel>, result: WorkspaceCommit<RigPreviewModel>,
                           summary: String, edits: List<WorkspaceDocumentOperation>): WorkspaceMutationResult {
            val changed = if (!result.applied) emptyList() else edits.flatMap { edit ->
                // Only strings name objects: physics_fit's target is a percent.
                listOf("layer_id", "parameter_id", "target", "id", "path_id", "instance_id").mapNotNull { field ->
                    (edit.request[field] as? JsonPrimitive)?.takeIf { it.isString }?.content
                }
            }.plus((before.document.deletedLayerIds - result.capture.document.deletedLayerIds) +
                (result.capture.document.deletedLayerIds - before.document.deletedLayerIds))
                .plus(createdObjectIds(before.model.rig.puppet, result.capture.model.rig.puppet)).distinct()
                .plus(result.capture.document.source.layers.map { it.id.raw }.filterNot { id -> before.document.source.layers.any { it.id.raw == id } }
                    .map { "layer:$it" })
                .plus(before.document.source.layers.map { it.id.raw }.filterNot { id -> result.capture.document.source.layers.any { it.id.raw == id } }
                    .map { "layer:$it" })
                .plus(result.capture.document.layout.materials.items.map { it.id }.filterNot { id -> before.document.layout.materials.item(id) != null }
                    .map { "material:$it" })
                .plus(result.capture.document.layout.materials.items.filter { item -> before.document.layout.materials.item(item.id)?.let { it !== item } == true }
                    .map { "material:${it.id}" })
                .plus(listOf("reference").filter { before.document.layout.reference != result.capture.document.layout.reference })
                .plus(listOf("drawing_kit").filter { before.document.layout.drawingKit != result.capture.document.layout.drawingKit })
                .plus(WorkspaceSidecarEdits.changed(before.document, before.model.rig.puppet, result.capture.document, result.capture.model.rig.puppet)).distinct()
            return WorkspaceMutationResult(result.capture.historyHead, result.capture.revision, emptyList(), summary,
                affectedObjectIds = changed, applied = result.applied, state = result.capture.state, projectId = result.capture.projectId,
                geometryDiagnostics = result.geometryDiagnostics,
                // A batch that replaced images or moved tiles says how the atlas came out, as the single texture edits do.
                atlasFit = result.capture.model.atlas.fit.takeIf { edits.any { it.operation in WorkspaceTextureEdits.supported } },
                atlasNotices = if (edits.none { it.operation in WorkspaceTextureEdits.supported }) emptyList()
                    else atlasBudgetNotices(result.capture.model.atlas, result.capture.model.config.effectiveAtlasBudget(),
                        result.capture.document.textureOverrides))
        }

        /** Stable handles include generated IDs even when a request omitted an optional ID. */
        fun createdObjectIds(before: PuppetModel, after: PuppetModel): List<String> {
            fun ids(puppet: PuppetModel): Set<String> = buildSet {
                puppet.drawables.forEach { add("mesh:${it.id.raw}") }
                puppet.deformers.forEach { add("${if (it is Deformer.Warp) "warp" else "rotation"}:${it.id.raw}") }
                puppet.glues.forEach { it.id?.let { id -> add("glue:$id") } }
                puppet.deformPaths.forEach { add("path:${it.id}") }
                puppet.parameters.forEach { add("parameter:${it.id.raw}") }
            }
            return (ids(after) - ids(before)).toList()
        }

        internal fun stepCreatedObjectIds(
            beforeDoc: WorkspaceDocument,
            beforePuppet: PuppetModel,
            afterDoc: WorkspaceDocument,
            afterPuppet: PuppetModel,
        ): List<String> = buildList {
            addAll(createdObjectIds(beforePuppet, afterPuppet))
            val beforeLayers = beforeDoc.source.layers.mapTo(HashSet()) { it.id.raw }
            afterDoc.source.layers.forEach { if (it.id.raw !in beforeLayers) add("layer:${it.id.raw}") }
            val beforeMaterials = beforeDoc.layout.materials.items.mapTo(HashSet()) { it.id }
            afterDoc.layout.materials.items.forEach { if (it.id !in beforeMaterials) add("material:${it.id}") }
            val beforeMotions = io.github.psd2live.core.MotionCatalog.entries(beforeDoc.rigEdits).mapTo(HashSet()) { it.id }
            io.github.psd2live.core.MotionCatalog.entries(afterDoc.rigEdits).forEach { if (it.id !in beforeMotions) add("motion:${it.id}") }
            val beforePhysics = beforeDoc.rigEdits.physicsEdits.mapTo(HashSet()) { it.id }
            afterDoc.rigEdits.physicsEdits.forEach { if (it.id !in beforePhysics) add("physics:${it.id}") }
            val beforeSims = beforeDoc.rigEdits.simEdits.mapTo(HashSet()) { it.id }
            afterDoc.rigEdits.simEdits.forEach { if (it.id !in beforeSims) add("simulation:${it.id}") }
            val beforeSwings = beforeDoc.rigEdits.swingEdits.mapTo(HashSet()) { it.id }
            afterDoc.rigEdits.swingEdits.forEach { if (it.id !in beforeSwings) add("swing:${it.id}") }
        }.distinct()

        internal fun stepChangedObjectIds(
            beforeDoc: WorkspaceDocument,
            beforePuppet: PuppetModel,
            afterDoc: WorkspaceDocument,
            afterPuppet: PuppetModel,
            edit: WorkspaceDocumentOperation,
            stepCreated: List<String>,
        ): List<String> = buildList {
            listOf("layer_id", "parameter_id", "target", "id", "path_id", "instance_id").forEach { field ->
                (edit.request[field] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::add)
            }
            addAll(beforeDoc.deletedLayerIds - afterDoc.deletedLayerIds)
            addAll(afterDoc.deletedLayerIds - beforeDoc.deletedLayerIds)
            addAll(stepCreated)
            val afterLayers = afterDoc.source.layers.mapTo(HashSet()) { it.id.raw }
            beforeDoc.source.layers.forEach { if (it.id.raw !in afterLayers) add("layer:${it.id.raw}") }
            afterDoc.layout.materials.items.forEach { item ->
                if (beforeDoc.layout.materials.item(item.id)?.let { it !== item } == true) add("material:${item.id}")
            }
            if (beforeDoc.layout.reference != afterDoc.layout.reference) add("reference")
            if (beforeDoc.layout.drawingKit != afterDoc.layout.drawingKit) add("drawing_kit")
            addAll(WorkspaceSidecarEdits.changed(beforeDoc, beforePuppet, afterDoc, afterPuppet))
        }.distinct()

        internal fun inferRequestTarget(edit: WorkspaceDocumentOperation): String? {
            fun str(key: String) = (edit.request[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
            str("target")?.let { return it }
            str("parameter_id")?.let { return "parameter:$it" }
            str("layer_id")?.let { return "layer:$it" }
            str("path_id")?.let { return "path:$it" }
            str("instance_id")?.let { return "modifier:$it" }
            str("id")?.let { id ->
                val prefix = when {
                    edit.operation == "canvas_warp" -> "warp:"
                    edit.operation == "canvas_rotation" -> "rotation:"
                    edit.operation == "canvas_glue" -> "glue:"
                    edit.operation.startsWith("motion_") -> "motion:"
                    edit.operation.startsWith("physics_") -> "physics:"
                    edit.operation.startsWith("simulation_") -> "simulation:"
                    edit.operation.startsWith("swing_") -> "swing:"
                    edit.operation.startsWith("material_") -> "material:"
                    else -> ""
                }
                return if (':' in id) id else "$prefix$id"
            }
            return null
        }
    }
}
