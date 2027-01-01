/**
 * Modifier stack authoring, planning, conversion, upgrade, and inspection operation registration and queries.
 */
package io.github.psd2live.application

import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.ModifierPluginReference
import io.github.psd2live.core.modifier.RigModifierAlgorithms
import io.github.psd2live.core.modifier.RigModifierOrganization
import io.github.psd2live.core.modifier.RigModifierStack
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

fun registerModifierOperations(registry: WorkspaceOperationRegistry, workspace: WorkspaceBackend, jobs: WorkspaceJobs) {
    for (id in WorkspaceModifierEdits.supported) registry.register(WorkspaceOperationDefinition(id,
        when (id) {
            WorkspaceMouthArtwork.USE_OPENING ->
                "Use the unambiguous hidden open-mouth artwork of an active fitted Mouth modifier. Enables only the opening and its matching teeth or tongue in the project. The PSD and fitted keyforms are retained. Creates one undoable history edit. Returns a process job."
            WorkspaceModifierUpgrade.OPERATION ->
                "Explicitly upgrade one pinned modifier instance (instance_id, optional target_version defaulting to latest) or all outdated instances (upgrade_all=true) in one atomic, reversible history commit. " +
                    "Runs in an isolated candidate rebuild before CAS commit; if an upgraded plugin fails, the document is untouched. Returns a process job; use job_wait/job_get for its committed state."
            else ->
                "Edit explicit modifier content in one atomic history transaction. Add captures stable targets; optional IDs may be fixed before a batch. " +
                    "Groups add independent instances with a common origin. Optional index inserts an item explicitly; omission appends. Omitted version selects the highest registered version. Moving changes evaluation order and invalid dependencies fail. " +
                    "modifier_organize changes presentation folders and sibling order only; evaluation order is unchanged. " +
                    "Apply materializes either the selected modifier at its original evaluation position (scope=selected) or the complete prefix (scope=prefix, default), and verifies the final result before committing. " +
                    "Convert explicitly migrates a legacy project: mode=stack (default) rebuilds an editable modifier stack (refusing differences unless accept_differences=true); mode=bake freezes the evaluated legacy rig directly into ordinary static content with an empty stack. Other operations require an explicit stack. " +
                    "modifier_initialize finishes source import after splitting/naming artwork. Requires a pristine empty modifier stack; modifiers selects the original import mode and preset supplies custom choices only. Existing/applied stacks are rejected. " +
                    "modifier_switch replaces the entire preset using an ID from the preference preset library while preserving ordinary authored content; incompatible authored overrides block replacement. " +
                    "Returns a process job; use job_wait/job_get for its committed state."
        },
        WorkspaceModifierSchemas.request(id), WorkspaceOperationKind.DOCUMENT, jobBacked = true, batchable = true,
        resultSchema = requireNotNull(WorkspaceJobResultSchemas.operationOutput(id)), jobResultSchema = WorkspaceJobResultSchemas.result(id),
        summary = when (id) {
            "modifier_add" -> "Add a modifier instance or group to the explicit modifier stack."
            "modifier_update" -> "Update configuration or targets of an existing modifier instance."
            "modifier_move" -> "Reorder a modifier instance in evaluation order."
            "modifier_remove" -> "Remove a modifier instance from the modifier stack."
            "modifier_enable" -> "Enable or disable a modifier instance without removing it."
            "modifier_apply" -> "Materialize/bake a selected modifier or stack prefix into ordinary content."
            "modifier_convert" -> "Migrate a legacy project to an explicit modifier stack or freeze it into static content."
            "modifier_organize" -> "Rearrange modifier presentation folders without changing evaluation order."
            "modifier_initialize" -> "Initialize an empty modifier stack after splitting/naming source artwork."
            "modifier_switch" -> "Replace the entire modifier stack with a saved preset from preferences."
            WorkspaceMouthArtwork.USE_OPENING -> "Enable hidden open-mouth artwork for an active fitted Mouth modifier."
            "modifier_freeze_ir" -> "Freeze the currently evaluated or restored IR directly into ordinary static content and clear the modifier stack (Path 1.3 recovery; undoable)."
            "modifier_extract_overrides" -> "Extract legacy overrides attached to a procedural modifier into an explicit reorderable manual-edit stage immediately after it."
            "modifier_prune_orphaned_overrides" -> "Remove orphaned post-modifier override commands on a modifier instance while retaining valid overrides."
            WorkspaceModifierUpgrade.OPERATION -> "Upgrade one or all outdated modifier instances to a newer plugin version."
            else -> "Edit explicit modifier stack content in one atomic history commit."
        })) { request, context ->
        startDocumentBatch(workspace, workspace, jobs, id, request.reqString("state"),
            when (id) {
                "modifier_convert" -> if (request.optString("mode") == "bake") "Froze legacy rig to static content" else "Converted model presets"
                "modifier_freeze_ir" -> "Froze evaluated IR to static content"
                "modifier_extract_overrides" -> "Extracted manual edits to explicit stage"
                "modifier_prune_orphaned_overrides" -> "Pruned orphaned modifier overrides"
                WorkspaceMouthArtwork.USE_OPENING -> "Used hidden opening artwork"
                WorkspaceModifierUpgrade.OPERATION -> if (request.optBoolOrNull("upgrade_all") == true) {
                    "Upgraded all modifiers"
                } else {
                    "Upgraded modifier ${request.optString("instance_id").orEmpty()}".trim()
                }
                else -> "Edited modifier stack"
            }, listOf(WorkspaceDocumentOperation(id, JsonObject(request - "state"))), context.author)
    }
    registry.register(WorkspaceOperationDefinition("modifier_catalog", "List registered modifier algorithms, versions and dependencies.",
        WorkspaceResultSchema.obj(emptyMap()), WorkspaceOperationKind.QUERY, workspaceBound = false,
        resultSchema = WorkspaceModifierSchemas.catalog)) { _, _ -> WorkspaceOperationOutput(buildJsonObject {
            putJsonArray("types") { RigModifierAlgorithms.registry.definitions.forEach { definition -> addJsonObject {
                put("type", definition.type); put("version", definition.version)
                put("role", definition.role.wire)
                put("requires", JsonArray(definition.requires.sorted().map(::JsonPrimitive)))
                put("optional_upstream", JsonArray(definition.optionalUpstream.sorted().map(::JsonPrimitive)))
                put("provides", JsonArray(definition.provides.sorted().map(::JsonPrimitive)))
                put("exclusive_family", definition.exclusiveFamily?.let(::JsonPrimitive) ?: JsonNull)
            } } }
            putJsonArray("groups") { WorkspaceModifierPlan.groupCatalog.forEach { group -> addJsonObject {
                put("id", group.id); put("algorithm", group.algorithm); put("richness", group.richness)
                put("types", JsonArray(group.types.map(::JsonPrimitive)))
            } } }
            put("baselines", JsonArray(WorkspacePresetBaseline.ids.map(::JsonPrimitive)))
            putJsonArray("presets") { WorkspaceModelPresetLibrary.shared.snapshot().forEach { preset -> addJsonObject {
                put("id", preset.id); put("name", preset.name); put("name_key", preset.nameKey?.let(::JsonPrimitive) ?: JsonNull)
            } } }
        }) }
    registry.register(WorkspaceOperationDefinition("modifier_plan", "Plan source bindings, a legacy or modern preset group at minimal/standard/full richness, or native swing/physics/simulation/motion at captured targets. " +
        "Optional physics presets capture the original front hair, back hair or eye jelly rules. Returns the complete additions with fixed IDs and reused or applied providers; publishes nothing. Dry-run its entries before adding the group.",
        WorkspaceModifierSchemas.planRequest, WorkspaceOperationKind.QUERY, workspaceBound = true, resultSchema = WorkspaceModifierSchemas.plan)) { request, _ ->
        WorkspaceOperationOutput(workspace.captureQueries().modifierPlan(request))
    }
    registry.register(WorkspaceOperationDefinition("modifier_apply_plan", "Preview the selected or prefix scope to materialize, disabled entries, retained cross-boundary dependencies, fixed-override warnings and unmatched authored edits. Does not mutate or evaluate a candidate; final application still validates the complete result. Use the returned state with modifier_apply.",
        WorkspaceResultSchema.obj(mapOf("id" to WorkspaceResultSchema.handle(), "scope" to WorkspaceResultSchema.choices("prefix", "selected")), setOf("id")), WorkspaceOperationKind.QUERY,
        workspaceBound = true, resultSchema = WorkspaceModifierSchemas.applyPlan)) { request, _ ->
        WorkspaceOperationOutput(workspace.captureQueries().modifierApplyPlan(request.reqString("id"),
            request.optString("scope") ?: "prefix"))
    }
    registry.register(WorkspaceOperationDefinition("modifier_convert_preview",
        "Dry-run migrating a legacy project (mode=stack or mode=bake) without modifying the document. Returns exact_match, changed fields, and per-object/rest_pose details so callers can inspect differences before committing modifier_convert.",
        WorkspaceModifierSchemas.convertPreviewRequest, WorkspaceOperationKind.QUERY, workspaceBound = true,
        resultSchema = WorkspaceModifierSchemas.convertPreview)) { request, _ ->
        WorkspaceOperationOutput(workspace.captureQueries().modifierConvertPreview(request.optString("mode") ?: "stack"))
    }
    registry.register(WorkspaceOperationDefinition("modifier_stack", "Read the captured stack, editable configurations and actual contributions. " +
        "Simulation bakes are summarized; geometry arrays are not returned. The state token identifies the snapshot to edit.",
        WorkspaceResultSchema.obj(emptyMap()), WorkspaceOperationKind.QUERY, workspaceBound = true, resultSchema = WorkspaceModifierSchemas.stack)) { _, _ ->
        WorkspaceOperationOutput(workspace.captureQueries().modifierStack())
    }
}

object WorkspaceModifierQueries {
    fun describe(capture: WorkspaceCapture<RigPreviewModel>): JsonObject = buildJsonObject {
        val raw = capture.document.rigEdits.modifierStack
        val stack = raw?.let(RigModifierStack::fromJson)
        val reports = capture.model.rig.modifierReport?.get("entries")?.jsonArray.orEmpty().associateBy {
            it.jsonObject.reqString("id")
        }
        put("state", capture.state); put("project_id", capture.projectId); put("history_node_id", capture.historyHead); put("revision", capture.revision)
        put("legacy", stack == null)
        put("organization", RigModifierOrganization.encode(stack?.let(RigModifierOrganization::nodes).orEmpty()))
        put("next_id", stack?.nextId ?: 1L)
        put("retired_ids", JsonArray(stack?.retiredIds.orEmpty().sorted().map(::JsonPrimitive)))
        putJsonArray("entries") {
            stack?.instances.orEmpty().forEach { instance ->
                val report = requireNotNull(reports[instance.id]) { "Captured modifier report is missing ${instance.id}" }.jsonObject
                add(buildJsonObject {
                    report.forEach { (key, value) -> put(key, value) }
                    instance.presetGroup?.let { put("group", it) }
                    instance.plugin?.let { put("plugin", Json.encodeToJsonElement(ModifierPluginReference.serializer(), it)) }
                    put("config", if (instance.type == "simulation") JsonObject(instance.config - "bake") else instance.config)
                    put("applied", instance.id in stack!!.appliedNodes)
                    if (instance.type == "simulation") RigSimEdit.fromJson(instance.config).bake?.let { put("bake", it.summary()) }
                })
            }
        }
    }
}
