/**
 * Operation registry, capability/ABI inference, schema validation, and request execution envelope definitions.
 */
package io.github.psd2live.application

import io.github.psd2live.project.MutationAuthor
import kotlinx.serialization.json.*
import java.nio.file.Path
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

enum class WorkspaceOperationKind { QUERY, DOCUMENT, SESSION, PROJECT, OUTPUT }

/** Runtime/export capability tier for an operation, orthogonal to MCP tool publication shape. */
enum class OperationCapability(val key: String) {
    /** Project/workspace/view/history/job/source/layout/help fundamentals independent of target runtime. */
    CORE("core"),

    /** Standard Live2D Cubism compatible authoring (cmo3/moc3/model3/physics3/motion3/exp3/pose3). */
    CUBISM("cubism"),

    /** Native p2lrt runtime extensions (ABI 1.6 SURF/TOCH/GRPH/COLL, live 2D simulation, interior/shadow). */
    P2LRT("p2lrt"),

    /** Algorithm plugin development, modifier stack management, and hot-reload loop. */
    DEV("dev");

    companion object {
        fun fromKey(key: String?): OperationCapability? =
            entries.firstOrNull { it.key.equals(key?.trim(), ignoreCase = true) }
    }
}

/** Per-session capability & capture view propagated from transport adapters via coroutine context. */
data class WorkspaceSessionView(
    val shape: String = "grouped",
    val scope: String = "all",
    val capabilities: Set<OperationCapability> = OperationCapability.entries.toSet(),
    val strictScope: Boolean = false,
    val captureDirectory: Path? = null,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WorkspaceSessionView>
}

fun inferOperationCapability(id: String): OperationCapability = when {
    id == "rig_generate" -> OperationCapability.CORE
    id == "simulation_bake" || id == "simulation_clear_bake" -> OperationCapability.CUBISM
    id.startsWith("plugin_") || id.startsWith("modifier_") -> OperationCapability.DEV
    id.startsWith("surface_") ||
        id.startsWith("touch_policy_") ||
        id.startsWith("logic_graph_") ||
        id.startsWith("collider_") ||
        id.startsWith("simulation_") ||
        id.startsWith("interior_") ||
        id.startsWith("shadow_") -> OperationCapability.P2LRT
    id.startsWith("project_") ||
        id.startsWith("workspace_") ||
        id.startsWith("view_") ||
        id.startsWith("history_") ||
        id.startsWith("job_") ||
        id.startsWith("layer_") ||
        id.startsWith("source_") ||
        id.startsWith("material_") ||
        id.startsWith("atlas_") ||
        id.startsWith("settings_") ||
        id.startsWith("snapshot_") ||
        id.startsWith("help_") ||
        id.startsWith("asset_") ||
        id.startsWith("reference_") -> OperationCapability.CORE
    else -> OperationCapability.CUBISM
}

fun inferOperationAbiVersion(id: String, capability: OperationCapability): String? =
    if (capability == OperationCapability.P2LRT && (
            id.startsWith("surface_") ||
            id.startsWith("touch_policy_") ||
            id.startsWith("logic_graph_") ||
            id.startsWith("collider_")
        )
    ) "1.6" else null

/** One definition drives publication, validation, capability discovery and adapter contract tests. */
data class WorkspaceOperationDefinition(
    val id: String,
    val description: String,
    val requestSchema: JsonObject,
    val kind: WorkspaceOperationKind,
    val batchable: Boolean = false,
    val jobBacked: Boolean = false,
    val idempotent: Boolean = kind == WorkspaceOperationKind.QUERY,
    /** Edits that delete, remove or clear what they name; a client may ask before calling them. */
    val destructive: Boolean = kind != WorkspaceOperationKind.QUERY && Regex("_(delete|remove|clear)(_|$)").containsMatchIn(id),
    val workspaceBound: Boolean = kind != WorkspaceOperationKind.QUERY,
    val resultSchema: JsonObject,
    val jobResultSchema: JsonObject? = null,
    val summary: String = defaultOperationSummary(description),
    val capability: OperationCapability = inferOperationCapability(id),
    val abiVersion: String? = inferOperationAbiVersion(id, capability),
) {
    init {
        require(Regex("[a-z][a-z0-9]*(?:_[a-z0-9]+)+").matches(id)) { "Use a domain_operation identifier" }
        require(description.isNotBlank()) { "Describe the operation" }
        require(requestSchema["type"] == JsonPrimitive("object")) { "Operation request must be an object" }
        require(requestSchema["additionalProperties"] == JsonPrimitive(false)) { "Operation request must reject unknown fields" }
        require(!batchable || kind == WorkspaceOperationKind.DOCUMENT) { "Only document edits are batchable" }
        checkOperationSchema(requestSchema)
        require(resultSchema["type"] == JsonPrimitive("object") && resultSchema["additionalProperties"] == JsonPrimitive(false)) {
            "Operation result must be a strict object"
        }
        checkOperationSchema(resultSchema)
        require(jobBacked == (jobResultSchema != null)) { "Every background operation must declare its terminal result" }
        jobResultSchema?.let {
            require(jobBacked) { "Only background operations have a job result schema" }
            require(it["type"] == JsonPrimitive("object") && it["additionalProperties"] == JsonPrimitive(false)) {
                "Job result must be a strict object"
            }
            checkOperationSchema(it)
        }
    }

    fun toJson(includeSchema: Boolean = false): JsonObject = buildJsonObject {
        put("id", id); put("description", description); put("kind", kind.name.lowercase())
        put("capability", capability.key)
        abiVersion?.let { put("abi_version", it) }
        put("workspace_bound", workspaceBound); put("batchable", batchable); put("job_backed", jobBacked)
        put("read_only", kind == WorkspaceOperationKind.QUERY)
        put("idempotent", idempotent); put("destructive", destructive)
        if (includeSchema) {
            put("request_schema", requestSchema)
            put("output_schema", responseEnvelope())
            jobResultSchema?.let { put("job_result_schema", it) }
        }
    }
}

/** Actor identity comes from the adapter, never from a client-supplied author field. */
data class WorkspaceOperationContext(val author: MutationAuthor)

fun defaultOperationSummary(description: String): String {
    val trimmed = description.trim()
    val end = Regex("\\.\\s").find(trimmed)?.range?.first
    val sentence = if (end == null) trimmed else trimmed.substring(0, end + 1)
    return if (sentence.length <= 140) sentence else sentence.take(137).trimEnd() + "..."
}

/** One envelope drives transport publication and validation, including rejection of unknown fields. */
fun WorkspaceOperationDefinition.requestEnvelope(): JsonObject = buildJsonObject {
    requestSchema["\$defs"]?.let { put("\$defs", it) }
    put("type", "object"); put("additionalProperties", false)
    put("properties", buildJsonObject { put("request", requestSchema) })
    put("required", JsonArray(listOf(JsonPrimitive("request"))))
}

class WorkspaceOperationRegistry(private val requests: WorkspaceRequestExecutor? = null) {
    private data class Entry(
        val definition: WorkspaceOperationDefinition,
        val execute: suspend (JsonObject, WorkspaceOperationContext) -> WorkspaceOperationOutput,
    )
    private val entries = linkedMapOf<String, Entry>()
    private var frozen = false

    fun register(
        definition: WorkspaceOperationDefinition,
        execute: suspend (JsonObject, WorkspaceOperationContext) -> WorkspaceOperationOutput,
    ) {
        check(!frozen) { "Operation registry has been published" }
        require(definition.id !in entries) { "Operation already registered: ${definition.id}" }
        val published = if (requests == null) definition else definition.withRequestContext()
        val businessFields = definition.requestSchema["properties"]?.jsonObject.orEmpty().keys
        entries[definition.id] = Entry(published) { request, context ->
            execute(if (requests == null) request else JsonObject(request - (setOf("project_id", "request_id", "state") - businessFields)), context)
        }
    }

    fun markBatchable(ids: Set<String>) {
        check(!frozen) { "Operation registry has been published" }
        ids.forEach { id ->
            val entry = requireEntry(id)
            require(entry.definition.kind == WorkspaceOperationKind.DOCUMENT) { "Only document edits can join a batch" }
            entries[id] = entry.copy(definition = entry.definition.copy(batchable = true))
        }
    }

    fun definitions(): List<WorkspaceOperationDefinition> {
        frozen = true
        return entries.values.map { it.definition }
    }

    fun definition(id: String): WorkspaceOperationDefinition = requireEntry(id).definition

    suspend fun invoke(id: String, request: JsonObject, context: WorkspaceOperationContext): WorkspaceOperationOutput {
        val entry = requireEntry(id)
        try {
            validateOperationSchema(request, entry.definition.requestSchema)
        } catch (failure: WorkspaceValidationException) {
            throw WorkspaceRequestValidationException(
                fieldPath = failure.fieldPath,
                message = failure.message ?: "Invalid request",
                expectedSchema = resolveFieldExpectedSchema(entry.definition.requestSchema, failure.fieldPath),
                cause = failure,
            )
        }
        val action: suspend () -> WorkspaceOperationOutput = {
            val output = entry.execute(request, context)
            validateWorkspaceResult(id, entry.definition.resultSchema, output.data)
            output
        }
        return requests?.execute(entry.definition, request, context, action) ?: action()
    }

    private fun requireEntry(id: String): Entry = entries[id] ?: throw IllegalArgumentException("Operation not found: $id")
}
