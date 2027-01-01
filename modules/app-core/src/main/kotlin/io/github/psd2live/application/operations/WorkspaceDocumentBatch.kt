/** Atomic document batch execution, `$alias`/`$steps` reference resolution, and preview/apply operation registration. */
package io.github.psd2live.application

import kotlinx.serialization.json.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import io.github.psd2live.project.WorkspaceMutationResult

class WorkspaceBatchEditException(
    val index: Int,
    val editOperation: String,
    cause: Exception,
    val alias: String? = null,
    val field: String? = null,
) : IllegalArgumentException(
    "Edit $index ($editOperation) failed: ${cause.message}" +
        if (cause.message == "Failed requirement." || cause.message.isNullOrBlank()) {
            cause.stackTrace.firstOrNull()?.let { " at ${it.className.substringAfterLast('.')}.${it.methodName}(${it.fileName}:${it.lineNumber})" }.orEmpty()
        } else "",
    cause,
)

/** Per-step receipt recorded during candidate preparation of an atomic batch. */
data class WorkspaceBatchStepResult(
    val index: Int,
    val alias: String?,
    val operation: String,
    val applied: Boolean,
    val created: List<String>,
    val changed: List<String>,
    val notices: List<String> = emptyList(),
    val primaryTarget: String? = null,
) {
    val primaryId: String? get() = primaryTarget?.substringAfter(':')

    fun toJson(): JsonObject = buildJsonObject {
        put("index", index)
        alias?.let { put("as", it) }
        put("operation", operation)
        put("applied", applied)
        put("created", JsonArray(created.map(::JsonPrimitive)))
        put("changed", JsonArray(changed.map(::JsonPrimitive)))
        put("notices", JsonArray(notices.map(::JsonPrimitive)))
    }
}

/**
 * Resolves `$alias.id`, `$alias.target`, `$steps[i].id`, and `$steps[i].target` references inside a batch member's
 * request during candidate preparation. Resolved literal IDs are applied directly to `SceneState`, preserving
 * Rebuild + Replay determinism.
 */
object WorkspaceBatchVariables {
    const val ALIAS_PATTERN = "^[A-Za-z_][A-Za-z0-9_-]*$"
    const val REF_PATTERN = "^\\$(?:[A-Za-z_][A-Za-z0-9_-]*|steps\\[[0-9]+\\])\\.(?:id|target)$"
    private val REF_REGEX = Regex("""\$(?:([A-Za-z_][A-Za-z0-9_-]*)|steps\[([0-9]+)\])\.([A-Za-z_][A-Za-z0-9_]*)""")

    fun validateAliases(edits: List<WorkspaceDocumentOperation>) {
        val seen = HashMap<String, Int>()
        edits.forEachIndexed { index, edit ->
            val alias = edit.alias ?: return@forEachIndexed
            if (alias == "steps") {
                throw WorkspaceBatchEditException(
                    index, edit.operation,
                    IllegalArgumentException("Batch alias 'steps' is reserved"),
                    alias = alias, field = "as",
                )
            }
            val previous = seen.put(alias, index)
            if (previous != null) {
                throw WorkspaceBatchEditException(
                    index, edit.operation,
                    IllegalArgumentException("Duplicate batch alias '$alias' (already used by step $previous)"),
                    alias = alias, field = "as",
                )
            }
        }
    }

    fun resolveRequest(
        stepIndex: Int,
        edit: WorkspaceDocumentOperation,
        priorSteps: List<WorkspaceBatchStepResult>,
        aliases: Map<String, WorkspaceBatchStepResult>,
    ): JsonObject {
        fun resolveString(raw: String, fieldPath: String): String {
            if ('$' !in raw) return raw
            return REF_REGEX.replace(raw) { match ->
                val aliasName = match.groupValues[1].takeIf { it.isNotEmpty() }
                val stepNumStr = match.groupValues[2].takeIf { it.isNotEmpty() }
                val property = match.groupValues[3]
                if (property != "id" && property != "target") {
                    throw WorkspaceBatchEditException(
                        stepIndex, edit.operation,
                        IllegalArgumentException("Unsupported batch reference property '.$property' in '${match.value}'; expected '.id' or '.target'"),
                        alias = edit.alias, field = fieldPath,
                    )
                }
                val referenced = if (aliasName != null) {
                    aliases[aliasName] ?: throw WorkspaceBatchEditException(
                        stepIndex, edit.operation,
                        IllegalArgumentException("Unknown or forward batch alias '$aliasName' in '${match.value}'"),
                        alias = edit.alias, field = fieldPath,
                    )
                } else {
                    val targetIdx = stepNumStr!!.toIntOrNull()
                    if (targetIdx == null || targetIdx !in priorSteps.indices) {
                        throw WorkspaceBatchEditException(
                            stepIndex, edit.operation,
                            IllegalArgumentException("Batch step reference '${match.value}' must refer to an earlier step (0..${stepIndex - 1})"),
                            alias = edit.alias, field = fieldPath,
                        )
                    }
                    priorSteps[targetIdx]
                }
                val resolved = if (property == "target") referenced.primaryTarget else referenced.primaryId
                resolved ?: throw WorkspaceBatchEditException(
                    stepIndex, edit.operation,
                    IllegalArgumentException("Referenced step ${referenced.index} (${referenced.operation}) did not produce an object id/target for '${match.value}'"),
                    alias = edit.alias, field = fieldPath,
                )
            }
        }

        fun visit(element: JsonElement, path: String): JsonElement = when (element) {
            is JsonObject -> JsonObject(
                element.entries.associate { (k, v) ->
                    val childPath = if (path.isEmpty()) k else "$path.$k"
                    val resolvedKey = resolveString(k, childPath)
                    resolvedKey to visit(v, childPath)
                },
            )
            is JsonArray -> JsonArray(element.mapIndexed { i, v -> visit(v, "$path[$i]") })
            is JsonPrimitive -> if (element.isString) JsonPrimitive(resolveString(element.content, path)) else element
        }

        return visit(edit.request, "").jsonObject
    }

    /** Relaxes string `pattern` constraints inside batch member schemas so `$alias.id`/`$alias.target` pass pre-validation. */
    fun allowRefsInSchema(schema: JsonObject): JsonObject {
        val next = schema.toMutableMap()
        val type = schema["type"]
        val allowsString = (type as? JsonPrimitive)?.contentOrNull == "string" ||
            (type as? JsonArray)?.any { (it as? JsonPrimitive)?.contentOrNull == "string" } == true
        if (allowsString) {
            val pattern = (schema["pattern"] as? JsonPrimitive)?.contentOrNull
            if (pattern != null) {
                next["pattern"] = JsonPrimitive("(?:$pattern)|$REF_PATTERN")
            }
        }
        schema["properties"]?.jsonObject?.let { props ->
            next["properties"] = JsonObject(props.mapValues { (_, v) ->
                (v as? JsonObject)?.let(::allowRefsInSchema) ?: v
            })
        }
        (schema["items"] as? JsonObject)?.let { items ->
            next["items"] = allowRefsInSchema(items)
        }
        (schema["additionalProperties"] as? JsonObject)?.let { addl ->
            next["additionalProperties"] = allowRefsInSchema(addl)
        }
        schema["oneOf"]?.jsonArray?.let { branches ->
            next["oneOf"] = JsonArray(branches.map { branch ->
                (branch as? JsonObject)?.let(::allowRefsInSchema) ?: branch
            })
        }
        return JsonObject(next)
    }
}

/** Each batchable operation's business request: its published schema without the shared request context. */
fun batchMemberSchemas(registry: WorkspaceOperationRegistry, allowVariableRefs: Boolean = false): Map<String, JsonObject> =
    WorkspaceDocumentEdits.supported.sorted().associateWith { id ->
        val published = registry.definition(id).requestSchema
        val contextFields = setOf("state", "project_id", "request_id")
        fun business(schema: JsonObject): JsonObject = JsonObject(schema + buildMap {
            put("properties", JsonObject(schema.getValue("properties").jsonObject - contextFields))
            put("required", JsonArray(schema["required"]?.jsonArray.orEmpty().filter { it.jsonPrimitive.content !in contextFields }))
            schema["oneOf"]?.jsonArray?.let { put("oneOf", JsonArray(it.map { branch -> business(branch.jsonObject) })) }
        })
        val stripped = business(published)
        if (allowVariableRefs) WorkspaceBatchVariables.allowRefsInSchema(stripped) else stripped
    }

/**
 * Starts one atomic document batch as the job [operation]. workspace_apply_edits and the intent operations that compile
 * to member edits share it, so every one of them prepares, rebuilds, checks and commits exactly the same way.
 */
suspend fun startDocumentBatch(port: WorkspaceDocumentPort, statePort: WorkspaceStatePort, jobs: WorkspaceJobs,
                                        operation: String, state: String, summary: String,
                                        edits: List<WorkspaceDocumentOperation>, author: io.github.psd2live.project.MutationAuthor,
                                        dryRun: Boolean = false) =
    startWorkspaceOperationJob(statePort, jobs, operation) {
        val coroutine = currentCoroutineContext()
        val execution = WorkspaceBatchJobExecution(
            edits = edits,
            completion = requireNotNull(coroutine[WorkspaceJobCompletion]),
            progress = coroutine[WorkspaceJobContext],
            previousState = state,
        )
        withContext(execution) {
            if (operation == "workspace_apply_edits") {
                edits.forEachIndexed { index, edit ->
                    if (edit.operation == WorkspaceMaterialPixels.REPLACE_IMAGE && "path" in edit.request) {
                        throw WorkspaceBatchEditException(
                            index,
                            edit.operation,
                            IllegalArgumentException("Use a single material_replace_image operation for file paths; batches accept png_base64"),
                            alias = edit.alias,
                            field = "path",
                        )
                    }
                }
            }
            if (dryRun) {
                WorkspaceOperationOutput(port.dryRunDocumentEdits(state, edits))
            } else {
                WorkspaceOperationOutput(
                    port.applyDocumentEdits(state, summary, edits, author).batchResult(
                        count = edits.size,
                        previousState = state,
                        created = execution.created(),
                        stepResults = execution.stepResults(),
                    ),
                )
            }
        }
    }

fun registerDocumentBatch(registry: WorkspaceOperationRegistry, port: WorkspaceDocumentPort,
                                   statePort: WorkspaceStatePort, jobs: WorkspaceJobs,
                                   /** The edits with the IDs of new motions chosen before they are recorded. */
                                   motionIds: (List<WorkspaceDocumentOperation>) -> List<WorkspaceDocumentOperation> = { it }) {
    val supported = WorkspaceDocumentEdits.supported
    registry.markBatchable(supported)
    fun variantsOf(allowRefs: Boolean) = batchMemberSchemas(registry, allowVariableRefs = allowRefs).map { (id, business) ->
        buildJsonObject {
            put("type", "object"); put("additionalProperties", false)
            putJsonObject("properties") {
                putJsonObject("operation") { put("type", "string"); put("const", id) }
                put("request", business)
                if (allowRefs) {
                    putJsonObject("as") {
                        put("type", "string"); put("minLength", 1); put("maxLength", 64)
                        put("pattern", WorkspaceBatchVariables.ALIAS_PATTERN)
                        put("description", "Optional step alias; later steps may reference \$<alias>.id or \$<alias>.target (or \$steps[i].id / \$steps[i].target).")
                    }
                }
            }
            put("required", JsonArray(listOf(JsonPrimitive("operation"), JsonPrimitive("request"))))
        }
    }
    val applyVariants = variantsOf(allowRefs = true)
    val previewVariants = variantsOf(allowRefs = false)
    fun schema(allowed: List<JsonObject>, includeDryRun: Boolean = false) = buildJsonObject {
        put("type", "object"); put("additionalProperties", false)
        putJsonObject("properties") {
            putJsonObject("state") { put("type", "string"); put("minLength", 1) }
            putJsonObject("summary") { put("type", "string"); put("minLength", 1); put("maxLength", 512) }
            if (includeDryRun) {
                putJsonObject("dry_run") {
                    put("type", "boolean")
                    put("description", "When true, runs candidate preparation, \$ref resolution, rebuild, and validation without committing state or history.")
                }
            }
            putJsonObject("edits") {
                put("type", "array"); put("minItems", 1); put("maxItems", 128)
                putJsonObject("items") { put("oneOf", JsonArray(allowed)) }
                put("description", "Ordered document edits. Each request uses its single operation's business fields, without state/project_id/request_id. Later edits see earlier candidates and may reference earlier steps via \$alias.id / \$alias.target / \$steps[i].id. All edits commit together or none do.")
            }
        }
        put("required", JsonArray(listOf(JsonPrimitive("state"), JsonPrimitive("edits"))))
    }
    registry.register(WorkspaceOperationDefinition("workspace_apply_edits",
        "Apply 1..128 document operations atomically. Supported members are marked batchable in discovery. Every member uses the exact single-operation business schema and may declare an optional `as` alias so later steps can reference `\$alias.id`, `\$alias.target`, or `\$steps[i].id` (resolved to literal IDs during candidate preparation). Pass `dry_run: true` to validate and inspect per-step results without committing state or history. Rebuilds and replays candidates in order, validates the final state and commits one history node; any invalid member, cancellation or state conflict leaves the entire workspace unchanged and reports `failed_step` + `rolled_back: true`. Returns a process-owned job handle; use job_wait/job_get for the committed state, created/changed handles, and `step_results`. Disconnecting does not cancel execution. Asset layers resolve immutable resources from the captured catalog. Session changes, jobs, project switching, resource writes and nested batches are excluded.",
        schema(applyVariants, includeDryRun = true), WorkspaceOperationKind.DOCUMENT, jobBacked = true,
        resultSchema = requireNotNull(WorkspaceJobResultSchemas.operationOutput("workspace_apply_edits")),
        jobResultSchema = WorkspaceJobResultSchemas.result("workspace_apply_edits"))) { request, context ->
        val edits = request.getValue("edits").jsonArray.map { raw ->
            val edit = raw.jsonObject
            WorkspaceDocumentOperation(
                operation = edit.getValue("operation").jsonPrimitive.content,
                request = edit.getValue("request").jsonObject,
                alias = edit["as"]?.jsonPrimitive?.contentOrNull,
            )
        }
        val dryRun = request["dry_run"]?.jsonPrimitive?.booleanOrNull ?: false
        startDocumentBatch(port, statePort, jobs, "workspace_apply_edits", request.getValue("state").jsonPrimitive.content,
            request["summary"]?.jsonPrimitive?.content ?: "Applied ${edits.size} document edits", motionIds(edits), context.author, dryRun = dryRun)
    }
    registry.register(WorkspaceOperationDefinition("workspace_preview_edits",
        "Dry-run 1..128 geometry authoring operations using the same ordered candidate preparation, rebuild and geometry gate as commit. No state, pose, history, dirty flag or resources are published. Returns a read-only job; diagnostics describe the captured input state. New IDs for canvas creation must be explicit so a later commit with the same state and edits reproduces the candidate revision. " +
            "layer_place is available here with parent_deformer_id or anchor_layer_id. The geometry scope is parent-local sampled keys, not visual quality or composed animation.",
        schema(previewVariants.filter { it.getValue("properties").jsonObject.getValue("operation").jsonObject.getValue("const").jsonPrimitive.content in WorkspaceGeometrySafety.operations }),
        WorkspaceOperationKind.QUERY, jobBacked = true, workspaceBound = true,
        resultSchema = requireNotNull(WorkspaceJobResultSchemas.operationOutput("workspace_preview_edits")),
        jobResultSchema = WorkspaceGeometrySafetySchemas.preview)) { request, _ ->
        val edits = request.getValue("edits").jsonArray.map { raw ->
            val edit = raw.jsonObject
            WorkspaceDocumentOperation(edit.getValue("operation").jsonPrimitive.content, edit.getValue("request").jsonObject)
        }
        startWorkspaceOperationJob(statePort, jobs, "workspace_preview_edits") {
            // The same IDs a commit of these edits would choose.
            WorkspaceOperationOutput(port.previewDocumentEdits(request.getValue("state").jsonPrimitive.content, motionIds(edits)))
        }
    }
    registry.register(WorkspaceOperationDefinition("workspace_preview_regeneration",
        "Dry-run 1..128 document operations - typically ones that regenerate the rig: settings_update, layer_classify, source splits, rig_update_generation - with the same ordered candidate preparation and rebuild as workspace_apply_edits, without publishing state, history or resources. Reports the checkpoints the commit would add to the journal (kind regeneration: what the generators make now merged onto the user's rig, with the issues the merge could not carry over cleanly; kind materialized: the authored rig checkpointed before new entries) and the object handles the candidate adds and removes. For explicit stacks, modifiers reports the candidate entries, dependency status, actual contributions and override conflicts before committing. Asset layer operations are excluded. Returns a read-only job.",
        schema(previewVariants.filter { it.getValue("properties").jsonObject.getValue("operation").jsonObject.getValue("const").jsonPrimitive.content !in WorkspaceAssetLayerEdits.supported }),
        WorkspaceOperationKind.QUERY, jobBacked = true, workspaceBound = true,
        resultSchema = requireNotNull(WorkspaceJobResultSchemas.operationOutput("workspace_preview_regeneration")),
        jobResultSchema = WorkspaceJobResultSchemas.regenerationPreview)) { request, _ ->
        val edits = request.getValue("edits").jsonArray.map { raw ->
            val edit = raw.jsonObject
            WorkspaceDocumentOperation(edit.getValue("operation").jsonPrimitive.content, edit.getValue("request").jsonObject)
        }
        startWorkspaceOperationJob(statePort, jobs, "workspace_preview_regeneration") {
            WorkspaceOperationOutput(port.previewRegeneration(request.getValue("state").jsonPrimitive.content, edits))
        }
    }
}

fun WorkspaceMutationResult.batchResult(
    count: Int,
    previousState: String? = null,
    created: List<String>? = null,
    stepResults: List<WorkspaceBatchStepResult>? = null,
): JsonObject = buildJsonObject {
    put("project_id", requireNotNull(projectId)); put("state", requireNotNull(state))
    previousState?.let { put("previous_state", it) }
    put("history_node_id", historyNodeId); put("revision", revisionId); put("applied", applied)
    put("edit_count", count)
    created?.let { put("created", JsonArray(it.map(::JsonPrimitive))) }
    put("changed", JsonArray(affectedObjectIds.map(::JsonPrimitive)))
    stepResults?.let { put("step_results", JsonArray(it.map(WorkspaceBatchStepResult::toJson))) }
    geometryDiagnostics?.let { put("geometry_diagnostics", it) }
    atlasFit?.let { fit -> put("atlas_fit", fit); put("notices", JsonArray(atlasNotices.map(::JsonPrimitive))) }
}

/** Only the exact batch owns this completion marker; nested or unrelated document work cannot claim it. */
class WorkspaceBatchJobExecution(
    val edits: List<WorkspaceDocumentOperation>,
    private val completion: WorkspaceJobCompletion,
    private val progress: WorkspaceJobContext?,
    private val previousState: String? = null,
    private val output: ((WorkspaceMutationResult) -> WorkspaceOperationOutput)? = null,
) : AbstractCoroutineContextElement(Key) {
    constructor(
        edits: List<WorkspaceDocumentOperation>,
        completion: WorkspaceJobCompletion,
        progress: WorkspaceJobContext?,
        output: (WorkspaceMutationResult) -> WorkspaceOperationOutput,
    ) : this(edits, completion, progress, previousState = null, output = output)
    companion object Key : CoroutineContext.Key<WorkspaceBatchJobExecution>
    private val stepResultsRef = AtomicReference<List<WorkspaceBatchStepResult>?>(null)
    private val createdRef = AtomicReference<List<String>?>(null)

    fun recordSteps(steps: List<WorkspaceBatchStepResult>, created: List<String>) {
        stepResultsRef.set(steps)
        createdRef.set(created)
    }

    fun stepResults(): List<WorkspaceBatchStepResult>? = stepResultsRef.get()
    fun created(): List<String>? = createdRef.get()

    fun preparing(index: Int) {
        val op = edits[index].operation
        progress?.progress(
            0.05f + 0.85f * index / edits.size,
            "Preparing and rebuilding edit ${index + 1}/${edits.size}: $op",
            WorkspaceJobStep(index = index, total = edits.size, operation = op, stage = "preparing"),
        )
    }
    fun baking(index: Int, id: String, fraction: Float) {
        val op = edits[index].operation
        progress?.progress(
            0.05f + 0.85f * (index + 0.85f * fraction) / edits.size,
            "Baking simulation $id in edit ${index + 1}/${edits.size}",
            WorkspaceJobStep(index = index, total = edits.size, operation = op, stage = "baking"),
        )
    }
    fun fitting(index: Int, id: String, fraction: Float) {
        val op = edits[index].operation
        progress?.progress(
            0.05f + 0.85f * (index + 0.85f * fraction) / edits.size,
            "Fitting physics $id in edit ${index + 1}/${edits.size}",
            WorkspaceJobStep(index = index, total = edits.size, operation = op, stage = "fitting"),
        )
    }
    fun painting(index: Int, fraction: Float, message: String) {
        val op = edits[index].operation
        progress?.progress(
            0.05f + 0.85f * (index + 0.85f * fraction) / edits.size,
            "$message in edit ${index + 1}/${edits.size}",
            WorkspaceJobStep(index = index, total = edits.size, operation = op, stage = "painting"),
        )
    }
    fun committing() {
        progress?.progress(
            0.95f,
            "Committing atomic document batch",
            WorkspaceJobStep(index = (edits.size - 1).coerceAtLeast(0), total = edits.size, operation = "commit", stage = "committing"),
        )
    }
    fun committed(result: WorkspaceMutationResult) {
        val encoded = output?.invoke(result) ?: WorkspaceOperationOutput(
            result.batchResult(
                count = edits.size,
                previousState = previousState,
                created = createdRef.get(),
                stepResults = stepResultsRef.get(),
            ),
        )
        completion.committed(encoded)
    }
}
