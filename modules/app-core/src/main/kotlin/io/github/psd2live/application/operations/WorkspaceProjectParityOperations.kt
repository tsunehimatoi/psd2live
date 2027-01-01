/** Schemas and operations for UI-parity project opening, embedded plugin trust, and clipboard actions. */
package io.github.psd2live.application

import io.github.psd2live.project.MutationAuthor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.nio.file.Path

/** Strict request/result contracts for UI-parity project & cross-project clipboard operations. */
object WorkspaceProjectParitySchemas {
    private val s = WorkspaceResultSchema

    val openCopyRequest: JsonObject = buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        putJsonObject("properties") {
            putJsonObject("path") {
                put("type", "string")
                put("minLength", 1)
                put("description", "Absolute local path to the .psd2live project archive to open as a detached copy.")
            }
            putJsonObject("discard_unsaved") {
                put("type", "boolean")
                put("description", "Discard unsaved edits in the currently open project (default false).")
            }
        }
        putJsonArray("required") { add("path") }
    }

    val openCopyJobResult: JsonObject
        get() = WorkspaceJobResultSchemas.result("project_open_copy")

    val openCopyOperationOutput: JsonObject
        get() = WorkspaceJobResultSchemas.snapshot("project_open_copy")

    val pluginsStatusRequest: JsonObject = buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        putJsonObject("properties") {}
        putJsonArray("required") {}
    }

    private val untrustedPluginItem = s.obj(
        linkedMapOf(
            "plugin_id" to s.handle(),
            "version" to s.handle(),
            "sha256" to s.handle(),
            "short_sha256" to s.handle(),
            "size_bytes" to s.integer(0),
        ),
    )

    private val externalArtifactItem = s.obj(
        linkedMapOf(
            "artifact_id" to s.handle(),
            "sha256" to s.handle(),
            "source_ref" to s.string(),
            "size_bytes" to s.integer(0),
            "kind" to s.string(),
        ),
    )

    private val externalOnlyPluginItem = s.obj(
        linkedMapOf(
            "plugin_id" to s.handle(),
            "version" to s.handle(),
            "sha256" to s.handle(),
            "size_bytes" to s.integer(0),
            "installed_locally" to s.boolean(),
            "external_artifacts" to s.array(externalArtifactItem),
        ),
    )

    val pluginsStatusResult: JsonObject = s.obj(
        linkedMapOf(
            "project_id" to s.nullable(s.handle()),
            "pending_untrusted" to s.array(untrustedPluginItem),
            "external_only" to s.array(externalOnlyPluginItem),
        ),
    )

    val pluginsTrustRequest: JsonObject = buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        putJsonObject("properties") {
            putJsonObject("action") {
                put("type", "string")
                putJsonArray("enum") { add("trust"); add("keep_materialized") }
                put("description", "Whether to trust embedded plugins ('trust') or keep them disabled in materialized-only mode ('keep_materialized').")
            }
            putJsonObject("sha256s") {
                put("type", "array")
                putJsonObject("items") { put("type", "string"); put("minLength", 1) }
                put("description", "SHA-256 digests of embedded plugins to trust when action='trust'.")
            }
            putJsonObject("trust_all") {
                put("type", "boolean")
                put("description", "When action='trust', trust all currently pending untrusted embedded plugins.")
            }
        }
        putJsonArray("required") { add("action") }
    }

    val pluginsTrustResult: JsonObject = s.obj(
        linkedMapOf(
            "action" to s.choices("trust", "keep_materialized"),
            "trusted_sha256s" to s.array(s.handle()),
            "remaining_pending_count" to s.integer(0),
        ),
    )

    val clipboardCopyRequest: JsonObject = buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        putJsonObject("properties") {
            putJsonObject("targets") {
                put("type", "array")
                put("minItems", 1)
                putJsonObject("items") { put("type", "string"); put("minLength", 1) }
                put("description", "Rig object IDs or target refs to extract into the cross-project clipboard.")
            }
        }
        putJsonArray("required") { add("targets") }
    }

    val clipboardCopyResult: JsonObject = s.obj(
        linkedMapOf(
            "copied" to s.boolean(),
            "clip_id" to s.handle(),
            "source_project_id" to s.nullable(s.handle()),
            "copied_at" to s.integer(0),
            "targets" to s.array(s.handle()),
        ),
        required = setOf("copied", "targets"),
    )

    val clipboardCutRequest: JsonObject = buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        putJsonObject("properties") {
            putJsonObject("state") {
                put("type", "string")
                put("minLength", 1)
                put("description", "Expected workspace state token for optimistic concurrency checks.")
            }
            putJsonObject("targets") {
                put("type", "array")
                put("minItems", 1)
                putJsonObject("items") { put("type", "string"); put("minLength", 1) }
                put("description", "Rig object IDs or target refs to cut into the cross-project clipboard and delete atomically.")
            }
            putJsonObject("summary") {
                put("type", "string")
                put("minLength", 1)
                put("description", "Optional history commit summary for the cut step.")
            }
        }
        putJsonArray("required") { add("targets") }
    }

    val clipboardCutResult: JsonObject = s.obj(
        linkedMapOf(
            "project_id" to s.handle(),
            "state" to s.handle(),
            "history_node_id" to s.handle(),
            "revision" to s.handle(),
            "applied" to s.boolean(),
            "cut" to s.boolean(),
            "clip_id" to s.handle(),
            "source_project_id" to s.nullable(s.handle()),
            "copied_at" to s.integer(0),
            "targets" to s.array(s.handle()),
            "deleted_count" to s.integer(0),
        ),
        required = setOf("project_id", "state", "history_node_id", "revision", "applied", "cut", "targets", "deleted_count"),
    )

    val clipboardPasteRequest: JsonObject = buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        putJsonObject("properties") {
            putJsonObject("state") {
                put("type", "string")
                put("minLength", 1)
                put("description", "Expected workspace state token for optimistic concurrency checks.")
            }
            putJsonObject("target_parent") {
                put("type", "string")
                put("minLength", 1)
                put("description", "Optional parent deformer or part ID under which pasted objects should be placed.")
            }
            putJsonObject("summary") {
                put("type", "string")
                put("minLength", 1)
                put("description", "Optional history commit summary for the paste step.")
            }
        }
        putJsonArray("required") {}
    }

    val clipboardPasteResult: JsonObject = s.obj(
        linkedMapOf(
            "project_id" to s.handle(),
            "state" to s.handle(),
            "history_node_id" to s.handle(),
            "revision" to s.handle(),
            "applied" to s.boolean(),
            "pasted_count" to s.integer(0),
            "created_parameter_count" to s.integer(0),
        ),
    )
}

/**
 * Registers UI-parity project and cross-project clipboard operations:
 * `project_open_copy`, `project_plugins_status`, `project_plugins_trust`,
 * `object_clipboard_copy`, `object_clipboard_cut`, and `object_clipboard_paste`.
 */
fun registerProjectParityOperations(
    registry: WorkspaceOperationRegistry,
    workspace: WorkspaceBackend,
    jobs: WorkspaceJobs,
) {
    registry.register(
        WorkspaceOperationDefinition(
            id = "project_open_copy",
            description = "Open a portable .psd2live project archive from an absolute path as a detached unsaved copy without locking or targeting the original archive file. Unsaved changes are rejected unless discard_unsaved=true. Returns a process-owned job handle.",
            requestSchema = WorkspaceProjectParitySchemas.openCopyRequest,
            kind = WorkspaceOperationKind.PROJECT,
            jobBacked = true,
            resultSchema = WorkspaceProjectParitySchemas.openCopyOperationOutput,
            jobResultSchema = WorkspaceProjectParitySchemas.openCopyJobResult,
            capability = OperationCapability.CORE,
        ),
    ) { request, _ ->
        val path = Path.of(request.getValue("path").jsonPrimitive.content).also {
            require(it.isAbsolute) { "Provide an absolute local path" }
        }
        val discardUnsaved = request["discard_unsaved"]?.jsonPrimitive?.boolean ?: false
        val execution = requireNotNull(currentCoroutineContext()[WorkspaceExecution])
        val captured = workspace.snapshot()
        execution.check(captured.projectId, captured.state)
        val started = jobs.start(
            operation = "project_open_copy",
            projectId = captured.projectId,
            inputState = captured.state,
            resultSchema = WorkspaceProjectParitySchemas.openCopyJobResult,
        ) {
            checkpoint()
            progress(0f, "Opening project copy")
            withContext(execution) {
                WorkspaceOperationOutput(workspace.openProjectCopyAt(path, discardUnsaved).lifecycleResult())
            }
        }
        WorkspaceOperationOutput(started.toJson(), started.result?.images.orEmpty())
    }

    registry.register(
        WorkspaceOperationDefinition(
            id = "project_plugins_status",
            description = "Inspect embedded v3 plugins awaiting trust (`pending_untrusted`) and heavy `external-only` plugins referenced by the current project. Returns empty lists on non-v3 or headless workspaces.",
            requestSchema = WorkspaceProjectParitySchemas.pluginsStatusRequest,
            kind = WorkspaceOperationKind.QUERY,
            workspaceBound = false,
            resultSchema = WorkspaceProjectParitySchemas.pluginsStatusResult,
            capability = OperationCapability.CORE,
        ),
    ) { _, _ ->
        val status = workspace.embeddedPluginsStatus()
        WorkspaceOperationOutput(
            buildJsonObject {
                if (status.projectId != null) put("project_id", status.projectId) else put("project_id", JsonNull)
                putJsonArray("pending_untrusted") {
                    status.pendingUntrusted.forEach { plugin ->
                        addJsonObject {
                            put("plugin_id", plugin.pluginId)
                            put("version", plugin.version)
                            put("sha256", plugin.sha256)
                            put("short_sha256", plugin.shortSha256)
                            put("size_bytes", plugin.sizeBytes)
                        }
                    }
                }
                putJsonArray("external_only") {
                    status.externalOnly.forEach { plugin ->
                        addJsonObject {
                            put("plugin_id", plugin.pluginId)
                            put("version", plugin.version)
                            put("sha256", plugin.sha256)
                            put("size_bytes", plugin.sizeBytes)
                            put("installed_locally", plugin.installedLocally)
                            putJsonArray("external_artifacts") {
                                plugin.externalArtifacts.forEach { artifact ->
                                    addJsonObject {
                                        put("artifact_id", artifact.artifactId)
                                        put("sha256", artifact.sha256)
                                        put("source_ref", artifact.sourceRef)
                                        put("size_bytes", artifact.sizeBytes)
                                        put("kind", artifact.kind)
                                    }
                                }
                            }
                        }
                    }
                }
            },
        )
    }

    registry.register(
        WorkspaceOperationDefinition(
            id = "project_plugins_trust",
            description = "Trust pending untrusted embedded v3 plugins by SHA-256 digest (or trust_all=true), or keep them disabled in materialized-only mode (`action=keep_materialized`). Safe no-op when no untrusted embedded plugins are pending.",
            requestSchema = WorkspaceProjectParitySchemas.pluginsTrustRequest,
            kind = WorkspaceOperationKind.SESSION,
            workspaceBound = false,
            resultSchema = WorkspaceProjectParitySchemas.pluginsTrustResult,
            capability = OperationCapability.CORE,
        ),
    ) { request, _ ->
        val action = request.getValue("action").jsonPrimitive.content
        val trusted = when (action) {
            "trust" -> {
                val explicit = request["sha256s"]?.jsonArray?.map { it.jsonPrimitive.content.trim().lowercase() }
                    ?.filter(String::isNotEmpty)
                    .orEmpty()
                val trustAll = request["trust_all"]?.jsonPrimitive?.boolean ?: false
                require(explicit.isNotEmpty() || trustAll) {
                    "Provide non-empty sha256s or set trust_all=true when action='trust'"
                }
                val targets = if (trustAll) {
                    (explicit + workspace.embeddedPluginsStatus().pendingUntrusted.map { it.sha256.lowercase() }).distinct()
                } else {
                    explicit.distinct()
                }
                if (targets.isNotEmpty()) {
                    workspace.trustProjectEmbeddedPlugins(targets)
                }
                targets
            }
            "keep_materialized" -> {
                workspace.keepProjectUntrustedPluginsMaterialized()
                emptyList()
            }
            else -> throw IllegalArgumentException("Unsupported action: $action")
        }
        val remaining = workspace.embeddedPluginsStatus().pendingUntrusted.size
        WorkspaceOperationOutput(
            buildJsonObject {
                put("action", action)
                putJsonArray("trusted_sha256s") { trusted.forEach(::add) }
                put("remaining_pending_count", remaining)
            },
        )
    }

    registry.register(
        WorkspaceOperationDefinition(
            id = "object_clipboard_copy",
            description = "Extract one or more Rig objects (and their source rasters) from the currently loaded project into the cross-project clipboard under ~/.psd2live/clipboard/ so they can be pasted into another project or instance.",
            requestSchema = WorkspaceProjectParitySchemas.clipboardCopyRequest,
            kind = WorkspaceOperationKind.SESSION,
            resultSchema = WorkspaceProjectParitySchemas.clipboardCopyResult,
            capability = OperationCapability.CUBISM,
        ),
    ) { request, _ ->
        val targets = request.getValue("targets").jsonArray.map { it.jsonPrimitive.content }.distinct()
        val meta = workspace.copyProjectObjectsToClipboard(targets)
        WorkspaceOperationOutput(
            buildJsonObject {
                put("copied", meta != null)
                if (meta != null) {
                    put("clip_id", meta.clipId)
                    if (meta.sourceProjectId != null) put("source_project_id", meta.sourceProjectId) else put("source_project_id", JsonNull)
                    put("copied_at", meta.copiedAt)
                }
                putJsonArray("targets") { targets.forEach(::add) }
            },
        )
    }

    registry.register(
        WorkspaceOperationDefinition(
            id = "object_clipboard_cut",
            description = "Extract one or more Rig objects (and their subtrees/source rasters) into the cross-project clipboard and atomically true-delete them from the current project as one undoable history step, so a subsequent object_clipboard_paste restores them cleanly.",
            requestSchema = WorkspaceProjectParitySchemas.clipboardCutRequest,
            kind = WorkspaceOperationKind.DOCUMENT,
            resultSchema = WorkspaceProjectParitySchemas.clipboardCutResult,
            capability = OperationCapability.CUBISM,
        ),
    ) { request, _ ->
        val expectedState = request["state"]?.jsonPrimitive?.contentOrNull
        if (expectedState != null) {
            val actualState = workspace.stateToken()
            if (actualState != null && actualState != expectedState) {
                throw WorkspaceConflict(expectedState, actualState)
            }
        }
        val targets = request.getValue("targets").jsonArray.map { it.jsonPrimitive.content }.distinct()
        val summary = request["summary"]?.jsonPrimitive?.contentOrNull ?: "Cut objects to cross-project clipboard"
        val outcome = workspace.cutProjectObjectsToClipboard(
            targets = targets,
            summary = summary,
            author = MutationAuthor.AGENT,
            expectedState = expectedState,
        )
        val lifecycle = outcome.result.lifecycleResult()
        WorkspaceOperationOutput(
            JsonObject(
                lifecycle + buildJsonObject {
                    put("cut", outcome.copy != null)
                    outcome.copy?.let { meta ->
                        put("clip_id", meta.clipId)
                        if (meta.sourceProjectId != null) put("source_project_id", meta.sourceProjectId) else put("source_project_id", JsonNull)
                        put("copied_at", meta.copiedAt)
                    }
                    putJsonArray("targets") { targets.forEach(::add) }
                    put("deleted_count", outcome.deletedCount)
                },
            ),
        )
    }

    registry.register(
        WorkspaceOperationDefinition(
            id = "object_clipboard_paste",
            description = "Paste the latest Rig object package from the cross-project clipboard into the currently loaded project as one atomic, undoable history step.",
            requestSchema = WorkspaceProjectParitySchemas.clipboardPasteRequest,
            kind = WorkspaceOperationKind.DOCUMENT,
            resultSchema = WorkspaceProjectParitySchemas.clipboardPasteResult,
            capability = OperationCapability.CUBISM,
        ),
    ) { request, _ ->
        val expectedState = request["state"]?.jsonPrimitive?.contentOrNull
        if (expectedState != null) {
            val actualState = workspace.stateToken()
            if (actualState != null && actualState != expectedState) {
                throw WorkspaceConflict(expectedState, actualState)
            }
        }
        val targetParent = request["target_parent"]?.jsonPrimitive?.contentOrNull
        val summary = request["summary"]?.jsonPrimitive?.contentOrNull ?: "Paste objects from cross-project clipboard"
        val outcome = workspace.pasteProjectObjectsFromClipboard(
            targetParent = targetParent,
            summary = summary,
            author = MutationAuthor.AGENT,
            expectedState = expectedState,
        )
        val lifecycle = outcome.result.lifecycleResult()
        WorkspaceOperationOutput(
            JsonObject(
                lifecycle + mapOf(
                    "pasted_count" to JsonPrimitive(outcome.pastedCount),
                    "created_parameter_count" to JsonPrimitive(outcome.createdParameterCount),
                ),
            ),
        )
    }
}
