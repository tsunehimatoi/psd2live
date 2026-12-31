package io.github.psd2live.application

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import java.io.IOException
import java.nio.file.AccessDeniedException
import io.github.psd2live.application.atlas.WorkspaceTileCollision

internal class WorkspaceUnsavedChanges : IllegalStateException("Current workspace has unsaved changes; save first or explicitly discard them")
internal class WorkspaceBusy : IllegalStateException("Workspace is busy")
/** An edit of the rig, or an export, on a project whose rig is not generated yet, or on a layer waiting for generation. */
internal class WorkspaceNotGenerated(message: String = "The project is not generated yet; generate the rig first (rig_generate)") : IllegalStateException(message)
/**
 * An edit naming a copy over the bangs ([io.github.psd2live.core.SeeThroughLayers]): the finished rig makes it from its
 * original and the settings, so nothing recorded on it would last. Edit [original], or the see-through settings.
 */
internal class WorkspaceGeneratedCopyEdit(val copy: String, val original: String) : IllegalArgumentException(
    "$copy is the copy of $original over the bangs, made anew on every build; edit $original, or the settings seeThroughBrows, seeThroughEyes and seeThroughOpacity")
internal class WorkspaceCheckTimeout : IllegalStateException("Disconnected mesh check timed out")
internal class WorkspaceOutputContractFailure(val operation: String, val validation: WorkspaceValidationException) :
    IllegalStateException("Operation $operation returned an invalid result: ${validation.message}", validation)
internal class WorkspaceRequestValidationException(
    val fieldPath: String,
    message: String,
    val expectedSchema: JsonObject? = null,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)
internal class WorkspaceCapabilityDisabledException(
    val operation: String,
    val capability: OperationCapability,
    val activeScope: String,
) : IllegalStateException(
    "Operation '$operation' requires capability '${capability.key}', which is disabled under strict scope '$activeScope'.",
)
internal class WorkspaceStageUnavailableException(
    val operation: String,
) : IllegalStateException(
    "Operation '$operation' requires a desktop or companion PSD2Live instance; this server is running headless without a windowing host.",
)

/** The same machine-readable failure is retained by jobs and returned by transport adapters. */
@ConsistentCopyVisibility
internal data class WorkspaceFailure private constructor(
    val code: String,
    val message: String,
    val details: JsonObject,
) {
    fun toJson(): JsonObject = JsonObject(details + mapOf("code" to JsonPrimitive(code), "message" to JsonPrimitive(message)))

    companion object {
        private val STATE_TOKEN_REGEX = Regex("^[^:]+:\\d+:\\d+$")

        internal fun looksLikeHistoryNodeId(expectedState: String, actualState: String): Boolean =
            expectedState.isNotBlank() &&
                !STATE_TOKEN_REGEX.matches(expectedState) &&
                STATE_TOKEN_REGEX.matches(actualState)

        fun from(failure: Throwable, schema: JsonObject? = null): WorkspaceFailure {
            require(failure !is CancellationException) { "Cancellation is a terminal job state, not a failure" }
            // Worker pools and coroutine adapters can wrap Errors. Classify by type throughout the
            // cause chain, never by a JVM's implementation-specific message such as "Java heap space".
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
            var cause: Throwable? = failure
            var resourceFailure: Throwable? = null
            while (cause != null && seen.add(cause)) {
                if (cause is OutOfMemoryError) { resourceFailure = cause; break }
                if (cause is StackOverflowError) resourceFailure = cause
                cause = cause.cause
            }
            if (resourceFailure != null) return WorkspaceFailure(
                if (resourceFailure is OutOfMemoryError) "out_of_memory" else "stack_overflow",
                if (resourceFailure is OutOfMemoryError)
                    "Not enough memory to complete this operation. Reduce the artwork size or layer count, close other projects, then retry."
                else "The operation exceeded the stack limit. Reduce the model hierarchy depth, then retry.",
                buildJsonObject { put("exception_type", resourceFailure.javaClass.name) },
            )
            fun JsonObjectBuilder.putBatchFailure(batch: WorkspaceBatchEditException) {
                put("edit_index", batch.index)
                put("edit_operation", batch.editOperation)
                put("rolled_back", true)
                putJsonObject("failed_step") {
                    put("index", batch.index)
                    batch.alias?.let { put("as", it) }
                    put("operation", batch.editOperation)
                    batch.field?.let { put("field", it) }
                }
            }
            val conversion = generateSequence(failure) { it.cause }.take(8)
                .filterIsInstance<WorkspaceModifierConversionMismatch>().firstOrNull()
            if (conversion != null) return WorkspaceFailure("modifier_conversion_mismatch", conversion.message.orEmpty(), buildJsonObject {
                put("fields", JsonArray(conversion.fields.map(::JsonPrimitive)))
                put("objects", conversion.objects)
                if (failure is WorkspaceBatchEditException) putBatchFailure(failure)
            })
            // A batch member's refusal keeps its own category.
            val notGenerated = generateSequence(failure) { it.cause }.take(8).firstOrNull { it is WorkspaceNotGenerated }
            if (notGenerated != null) return WorkspaceFailure("not_generated", notGenerated.message ?: "Not generated",
                if (failure is WorkspaceBatchEditException) buildJsonObject { putBatchFailure(failure) }
                else JsonObject(emptyMap()))
            val copyEdit = generateSequence(failure) { it.cause }.take(8).firstOrNull { it is WorkspaceGeneratedCopyEdit } as WorkspaceGeneratedCopyEdit?
            if (copyEdit != null) return WorkspaceFailure("generated_copy", copyEdit.message ?: "Generated copy", buildJsonObject {
                put("target", copyEdit.copy); put("original", copyEdit.original)
                if (failure is WorkspaceBatchEditException) putBatchFailure(failure)
            })
            // A refusal of a named kind keeps its category, inside a batch member too.
            val refusal = generateSequence(failure) { it.cause }.take(8).firstOrNull { it is io.github.psd2live.core.RigRefusal } as io.github.psd2live.core.RigRefusal?
            if (refusal != null) return WorkspaceFailure(refusal.code.json, refusal.message ?: refusal.code.json, buildJsonObject {
                refusal.target?.let { put("target", it) }
                if (failure is WorkspaceBatchEditException) putBatchFailure(failure)
            })
            val tileCollision = generateSequence(failure) { it.cause }.take(8).firstOrNull { it is WorkspaceTileCollision } as WorkspaceTileCollision?
            if (tileCollision != null) return WorkspaceFailure("tile_collides", tileCollision.message ?: "tile_collides", buildJsonObject {
                put("layer_ids", JsonArray(tileCollision.layerIds.map(::JsonPrimitive)))
                if (failure is WorkspaceBatchEditException) putBatchFailure(failure)
            })
            val code = when (failure) {
                is io.github.psd2live.project.LegacyProjectConversionRequiredException -> "legacy_project_conversion_required"
                is io.github.psd2live.project.UnsupportedProjectFormatException -> "unsupported_project_format"
                is io.github.psd2live.core.GeometrySafetyRejectedException -> "geometry_unsafe"
                is WorkspaceBatchEditException -> "invalid_edit"
                is WorkspaceTileCollision -> "tile_collides"
                is WorkspaceRequestValidationException, is WorkspaceValidationException -> "invalid_request"
                is WorkspaceCapabilityDisabledException -> "capability_disabled"
                is WorkspaceStageUnavailableException -> "stage_unavailable"
                is WorkspaceOutputContractFailure -> "output_contract"
                is WorkspaceConflict -> "state_conflict"
                is WorkspaceProjectConflict -> "project_conflict"
                is WorkspaceRequestReuse -> "request_id_reused"
                is WorkspaceUnsavedChanges -> "unsaved_changes"
                is WorkspaceBusy -> "workspace_busy"
                is WorkspaceCheckTimeout -> "mesh_check_timeout"
                is AccessDeniedException, is SecurityException -> "permission_denied"
                is IOException -> "io_error"
                is IllegalArgumentException -> "invalid_argument"
                is IllegalStateException -> "invalid_state"
                else -> "operation_failed"
            }
            val details = buildJsonObject {
                when (failure) {
                    is io.github.psd2live.project.LegacyProjectConversionRequiredException -> {
                        failure.archivePath?.let { put("archive_path", it.toString()) }
                        put("container_version", failure.containerVersion)
                        put("reasons", JsonArray(failure.reasons.map(::JsonPrimitive)))
                        put(
                            "recovery_hint",
                            "Run `p2l migrate \"${failure.archivePath ?: "<project.psd2live>"}\"` to convert this legacy archive explicitly (keeps a .bak.psd2live backup by default), or open it in the PSD2Live desktop app.",
                        )
                    }
                    is io.github.psd2live.project.UnsupportedProjectFormatException -> {
                        failure.containerVersion?.let { put("container_version", it) }
                        if (failure.missingCapabilities.isNotEmpty()) {
                            put("missing_capabilities", JsonArray(failure.missingCapabilities.sorted().map(::JsonPrimitive)))
                        }
                        if (failure.unsupportedSchemas.isNotEmpty()) {
                            putJsonObject("unsupported_schemas") {
                                failure.unsupportedSchemas.toSortedMap().forEach { (k, v) -> put(k, v) }
                            }
                        }
                    }
                    is io.github.psd2live.core.GeometrySafetyRejectedException -> put("diagnostics", failure.safetyReport.toJson())
                    is WorkspaceRequestValidationException -> {
                        put("field", failure.fieldPath)
                        (failure.expectedSchema ?: schema?.let { resolveFieldExpectedSchema(it, failure.fieldPath) })
                            ?.let { put("expected_schema", it) }
                    }
                    is WorkspaceValidationException -> {
                        put("field", failure.fieldPath)
                        schema?.let { resolveFieldExpectedSchema(it, failure.fieldPath) }
                            ?.let { put("expected_schema", it) }
                    }
                    is WorkspaceCapabilityDisabledException -> {
                        put("operation", failure.operation)
                        put("capability", failure.capability.key)
                        put("active_scope", failure.activeScope)
                        put(
                            "recovery_hint",
                            "Enable capability '${failure.capability.key}' by switching scope (e.g. X-P2L-Scope: ${if (failure.capability == OperationCapability.DEV) "all" else "p2lrt"}) or disabling strict_scope.",
                        )
                    }
                    is WorkspaceStageUnavailableException -> {
                        put("operation", failure.operation)
                        put(
                            "recovery_hint",
                            "Start a desktop companion instance with `p2l companion` or `p2l server start --companion`, or fall back to off-screen `view_render_model` captures.",
                        )
                    }
                    is WorkspaceOutputContractFailure -> {
                        put("field", failure.validation.fieldPath); put("operation", failure.operation)
                    }
                    is WorkspaceBatchEditException -> {
                        putBatchFailure(failure)
                    }
                    is WorkspaceTileCollision -> put("layer_ids", JsonArray(failure.layerIds.map(::JsonPrimitive)))
                    is WorkspaceProjectConflict -> {
                        put("expected_project", failure.expectedProject?.let(::JsonPrimitive) ?: JsonNull)
                        put("actual_project", failure.actualProject?.let(::JsonPrimitive) ?: JsonNull)
                    }
                    is WorkspaceConflict -> {
                        put("expected_state", failure.expectedState); put("actual_state", failure.actualState)
                        if (looksLikeHistoryNodeId(failure.expectedState, failure.actualState)) {
                            put(
                                "recovery_hint",
                                "Passed value '${failure.expectedState}' looks like a history_node_id or ref, not an opaque state token. " +
                                    "Pass the 'state' field from workspace_overview, workspace_inspect, or the previous write (current state: '${failure.actualState}').",
                            )
                        }
                    }
                }
            }
            return WorkspaceFailure(code, failure.message ?: "Operation failed", details)
        }
    }
}

/**
 * Resolves the sub-schema for [fieldPath] (e.g. `arguments.request.edits[0].mode` or `request.scale`)
 * inside [rootSchema], returning null when no specific field sub-schema can be located.
 */
internal fun resolveFieldExpectedSchema(rootSchema: JsonObject, fieldPath: String): JsonObject? {
    val segments = parseSchemaPath(fieldPath)
    if (segments.isEmpty()) return null
    val start = if (segments.first() == "arguments" && "request" in rootSchema["properties"]?.jsonObject.orEmpty()) {
        segments.drop(1)
    } else if (segments.first() == "arguments" && segments.getOrNull(1) == "request") {
        segments.drop(2)
    } else if (segments.first() == "request" && "request" !in rootSchema["properties"]?.jsonObject.orEmpty()) {
        segments.drop(1)
    } else {
        segments
    }
    if (start.isEmpty()) return rootSchema
    return walkSchema(rootSchema, rootSchema, start)
}

private fun parseSchemaPath(fieldPath: String): List<String> {
    if (fieldPath.isBlank()) return emptyList()
    val out = mutableListOf<String>()
    for (part in fieldPath.split('.')) {
        if (part.isEmpty()) continue
        var idx = 0
        val bracket = part.indexOf('[')
        if (bracket < 0) {
            out += part
        } else {
            if (bracket > 0) out += part.substring(0, bracket)
            idx = bracket
            while (idx < part.length && part[idx] == '[') {
                val close = part.indexOf(']', idx)
                if (close < 0) break
                out += "[]"
                idx = close + 1
            }
        }
    }
    return out
}

private fun walkSchema(root: JsonObject, current: JsonObject, segments: List<String>, depth: Int = 0): JsonObject? {
    if (depth > 16) return null
    val resolved = deref(root, current)
    if (segments.isEmpty()) return resolved
    val head = segments.first()
    val tail = segments.drop(1)
    if (head == "[]") {
        val items = resolved["items"] as? JsonObject ?: return null
        return walkSchema(root, items, tail, depth + 1)
    }
    val props = resolved["properties"] as? JsonObject
    val direct = props?.get(head) as? JsonObject
    if (direct != null && direct.isNotEmpty()) {
        return walkSchema(root, direct, tail, depth + 1)
    }
    val branches = resolved["oneOf"]?.jsonArray
    if (branches != null) {
        val matches = branches.mapNotNull { branch ->
            (branch as? JsonObject)?.let { walkSchema(root, it, segments, depth + 1) }
        }
        if (matches.size == 1) return matches.single()
        if (matches.isNotEmpty()) {
            val distinct = matches.distinct()
            return if (distinct.size == 1) distinct.single() else buildJsonObject { put("oneOf", JsonArray(distinct)) }
        }
    }
    val addProps = resolved["additionalProperties"] as? JsonObject
    if (addProps != null) return walkSchema(root, addProps, tail, depth + 1)
    return direct?.takeIf { it.isNotEmpty() }
}

private fun deref(root: JsonObject, schema: JsonObject): JsonObject {
    var cur = schema
    repeat(8) {
        val ref = cur["\$ref"]?.jsonPrimitive?.contentOrNull ?: return cur
        if (!ref.startsWith("#/\$defs/")) return cur
        val key = ref.removePrefix("#/\$defs/")
        cur = root["\$defs"]?.jsonObject?.get(key) as? JsonObject ?: return cur
    }
    return cur
}
