package io.github.psd2live.ui.state

import androidx.compose.runtime.*
import io.github.psd2live.application.WorkspaceReadPort
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.i18n.tr
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** A long-lived draft may follow pose-only commits, but never another document or project session. */
internal data class ModifierEditOrigin(val projectId: String?, val generation: Long, val historyHead: String)

/** Inline non-blocking legacy migration preview state. */
internal data class LegacyConversionPreview(
    val state: String,
    val mode: String,
    val origin: ModifierEditOrigin,
    val loading: Boolean = false,
    val exactMatch: Boolean = true,
    val modifierCount: Int = 0,
    val fields: List<String> = emptyList(),
    val objects: JsonObject = JsonObject(emptyMap()),
    val error: String? = null,
) {
    fun matches(projectId: String?, generation: Long, historyHead: String?): Boolean =
        origin.projectId == projectId &&
            origin.generation == generation &&
            origin.historyHead == historyHead
}

/** UI-only modifier session. Published documents and all commits remain owned by WorkspaceRuntime. */
internal class ModifierController(
    private val state: () -> PSD2LiveState,
    private val readPort: () -> WorkspaceReadPort?,
    private val stateToken: () -> String?,
    private val selectedObjectTargets: () -> List<String>,
    private val scope: CoroutineScope,
    private val submit: (String, String, List<WorkspaceDocumentOperation>, (String?) -> Unit) -> Unit,
    private val reportError: (String?) -> Unit,
) : AutoCloseable {
    var modifierAddition by mutableStateOf<ModifierAddition?>(null)
        private set
    var legacyConversionPreview by mutableStateOf<LegacyConversionPreview?>(null)
        private set
    private var modifierPreviewJob: kotlinx.coroutines.Job? = null
    private var legacyPreviewJob: kotlinx.coroutines.Job? = null
    private var modifierPreviewSequence = 0
    private var legacyPreviewSequence = 0
    private var session = 0L

    fun openModifierAddition(group: Boolean = false) {
        dismissModifierAddition()
        val model = state().previewModel ?: return
        val expected = stateToken() ?: return
        val objects = selectedObjectTargets()
        val selected = objects.filter { it.startsWith("mesh:") }.map { it.substringAfter(':') }
        val warp = if (!group && selected.isEmpty()) objects.firstOrNull { it.startsWith("warp:") }?.substringAfter(':') else null
        val authoredIds = model.authored.rig.puppet.drawables.mapTo(HashSet()) { it.id }
        val ids = selected.ifEmpty { model.rig.puppet.drawables.filter { it.mesh != null && it.id in authoredIds }.map { it.id.raw } }
        if (ids.isEmpty()) return
        modifierAddition = ModifierAddition(expected, if (warp != null) listOf(io.github.psd2live.core.modifier.ModifierTarget("deformer", warp))
            else ids.map { io.github.psd2live.core.modifier.ModifierTarget("mesh", it) })
        modifierAddition = modifierAddition?.copy(type = if (group) null else if (warp != null) "swing" else null,
            group = if (group) io.github.psd2live.application.WorkspaceModifierPlan.RECOMMENDED_GROUP else null)
    }

    fun dismissModifierAddition() { session++; modifierPreviewSequence++; modifierPreviewJob?.cancel(); modifierAddition = null }

    fun previewModifierAddition(type: String?, group: String?, configuration: kotlinx.serialization.json.JsonObject? = null, preset: String? = null) {
        val dialog = modifierAddition ?: return
        if (dialog.committing) return
        val workspace = readPort() ?: return
        modifierPreviewJob?.cancel()
        val sequence = ++modifierPreviewSequence
        modifierAddition = dialog.copy(type = type, group = group, preset = preset, configuration = configuration, plan = null, preview = null, loading = true, error = null)
        modifierPreviewJob = scope.launch {
            try {
                val (plan, preview) = withContext(Dispatchers.Default) {
                    val editedPlan = if (configuration != null && preset == null && group == null && type == dialog.type) {
                        dialog.plan?.let { previous ->
                            val entries = previous.getValue("entries").jsonArray
                            val entry = entries.lastOrNull()?.jsonObject
                            if (entry == null || entry["type"]?.jsonPrimitive?.content != type) null
                            else kotlinx.serialization.json.JsonObject(previous + ("entries" to kotlinx.serialization.json.JsonArray(
                                entries.dropLast(1) + kotlinx.serialization.json.JsonObject(entry + ("config" to configuration)))))
                        }
                    } else null
                    val plan = editedPlan ?: workspace.captureQueries().modifierPlan(kotlinx.serialization.json.buildJsonObject {
                        type?.let { put("type", it) }; group?.let { put("group", it) }; configuration?.let { put("config", it) }; preset?.let { put("preset", it) }
                        put("targets", kotlinx.serialization.json.JsonArray(dialog.targets.map { target -> kotlinx.serialization.json.buildJsonObject {
                            put("kind", target.kind); put("id", target.id)
                        } }))
                    })
                    if (plan.getValue("state").jsonPrimitive.content != dialog.state) throw io.github.psd2live.application.WorkspaceConflict(dialog.state, plan.getValue("state").jsonPrimitive.content)
                    withContext(Dispatchers.Main) {
                        if (sequence == modifierPreviewSequence) modifierAddition = modifierAddition?.copy(plan = plan)
                    }
                    val preview: kotlinx.serialization.json.JsonObject? = null
                    plan to preview
                }
                if (sequence == modifierPreviewSequence) modifierAddition = modifierAddition?.copy(plan = plan, preview = preview, loading = false)
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                if (sequence == modifierPreviewSequence) modifierAddition = modifierAddition?.copy(loading = false, error = failure.message)
            }
        }
    }

    fun switchModifierPreset(group: String, richness: String = "standard", skeleton: Boolean = false) {
        val dialog = modifierAddition ?: return
        if (dialog.committing) return
        val owner = session
        modifierPreviewSequence++
        modifierPreviewJob?.cancel()
        modifierAddition = dialog.copy(loading = true, committing = true)
        submit(dialog.state, tr("modifier.switch"), listOf(io.github.psd2live.application.WorkspaceDocumentOperation(
            "modifier_switch", kotlinx.serialization.json.buildJsonObject {
                put("group", group)
                put("richness", richness)
                put("skeleton", skeleton)
            }))) { failure ->
            if (owner != session) return@submit
            if (failure == null) dismissModifierAddition()
            else modifierAddition = modifierAddition?.copy(loading = false, committing = false, error = failure)
        }
    }

    fun confirmModifierAddition() {
        val dialog = modifierAddition ?: return
        val plan = dialog.plan ?: return
        if (dialog.loading || plan.getValue("entries").jsonArray.isEmpty()) return
        val owner = session
        modifierPreviewSequence++
        modifierPreviewJob?.cancel()
        modifierAddition = dialog.copy(loading = true, committing = true)
        submit(dialog.state, tr("modifier.history.add"), listOf(io.github.psd2live.application.WorkspaceDocumentOperation("modifier_add_group",
            kotlinx.serialization.json.buildJsonObject { put("group", plan.getValue("group")); put("entries", plan.getValue("entries")) }))) { failure ->
            if (owner != session) return@submit
            if (failure == null) dismissModifierAddition() else modifierAddition = modifierAddition?.copy(loading = false, committing = false, error = failure)
        }
    }

    /** Reject a field captured from a projection that has not caught up with the authoritative stack. */
    fun modifierEditOrigin(): ModifierEditOrigin? {
        val current = state()
        val head = current.historySnapshot?.headNodeId ?: return null
        modifierEditState() ?: return null
        return ModifierEditOrigin(current.projectId, current.projectOpenGeneration, head)
    }

    fun modifierEditState(origin: ModifierEditOrigin? = null): String? {
        val current = state()
        if (origin != null && (origin.projectId != current.projectId || origin.generation != current.projectOpenGeneration)) {
            reportError(tr("modifier.stale")); return null
        }
        val shown = state().rigEdits.modifierStack?.let(io.github.psd2live.core.modifier.RigModifierStack::fromJson)
        val observed = readPort()?.captureQueries()?.modifierStack() ?: return null
        val rows = observed.getValue("entries").jsonArray
        val entries = shown?.instances.orEmpty()
        val head = observed.getValue("history_node_id").jsonPrimitive.content
        val matches = current.historySnapshot?.headNodeId == head && (origin == null || origin.historyHead == head) &&
            observed.getValue("legacy").jsonPrimitive.boolean == (shown == null) &&
            rows.size == entries.size && entries.zip(rows).all { (instance, raw) ->
            val row = raw.jsonObject
            row.getValue("id").jsonPrimitive.content == instance.id && row.getValue("config") ==
                (if (instance.type == "simulation") kotlinx.serialization.json.JsonObject(instance.config - "bake") else instance.config) &&
                row.getValue("enabled").jsonPrimitive.boolean == instance.enabled
        }
        if (!matches) { reportError(tr("modifier.stale")); return null }
        return observed.getValue("state").jsonPrimitive.content
    }

    fun editModifier(operation: String, request: kotlinx.serialization.json.JsonObject, expectedState: String? = modifierEditState(),
                              onComplete: (String?) -> Unit = {}) {
        editModifiers(listOf(io.github.psd2live.application.WorkspaceDocumentOperation(operation, request)), expectedState, onComplete)
    }

    fun editModifiers(operations: List<io.github.psd2live.application.WorkspaceDocumentOperation>, expectedState: String? = modifierEditState(),
                               onComplete: (String?) -> Unit = {}) {
        if (operations.isEmpty()) { onComplete(null); return }
        val expected = expectedState ?: run { onComplete(tr("modifier.stale")); return }
        submit(expected, tr("modifier.history.edit"), operations) { failure ->
            if (failure != null) reportError(failure)
            onComplete(failure)
        }
    }

    fun applyModifierFix(
        fix: io.github.psd2live.core.modifier.ModifierFixAction,
        stack: io.github.psd2live.core.modifier.RigModifierStack? = null,
        onComplete: (String?) -> Unit = {},
    ) {
        val activeStack = stack ?: state().rigEdits.modifierStack?.let(io.github.psd2live.core.modifier.RigModifierStack::fromJson)
        val operations = buildModifierFixOperations(fix, activeStack)
        editModifiers(operations, onComplete = onComplete)
    }

    companion object {
        internal fun buildModifierFixOperations(
            fix: io.github.psd2live.core.modifier.ModifierFixAction,
            activeStack: io.github.psd2live.core.modifier.RigModifierStack? = null,
        ): List<WorkspaceDocumentOperation> = when (fix) {
            is io.github.psd2live.core.modifier.ModifierFixAction.EnableUpstream -> buildList {
                // Move consumer after downstream provider(s) BEFORE enabling them so per-op validateOrder passes.
                if (fix.moveInstanceId != null && fix.moveDestinationIndex != null) {
                    add(WorkspaceDocumentOperation("modifier_move", buildJsonObject {
                        put("id", fix.moveInstanceId)
                        put("index", fix.moveDestinationIndex)
                    }))
                }
                for (providerId in fix.providerIds) {
                    add(WorkspaceDocumentOperation("modifier_enable", buildJsonObject {
                        put("id", providerId)
                        put("enabled", true)
                    }))
                }
            }
            is io.github.psd2live.core.modifier.ModifierFixAction.MoveAfterDependencies -> listOf(
                WorkspaceDocumentOperation("modifier_move", buildJsonObject {
                    put("id", fix.instanceId)
                    put("index", fix.destinationIndex)
                }),
            )
            is io.github.psd2live.core.modifier.ModifierFixAction.RebindProviders -> {
                val instance = activeStack?.instances?.firstOrNull { it.id == fix.instanceId }
                listOf(
                    WorkspaceDocumentOperation("modifier_update", buildJsonObject {
                        put("id", fix.instanceId)
                        put("type", fix.type)
                        put("config", fix.updatedConfig)
                        instance?.plugin?.let { plugin ->
                            put("plugin", Json.encodeToJsonElement(io.github.psd2live.core.modifier.ModifierPluginReference.serializer(), plugin))
                        }
                    }),
                )
            }
            is io.github.psd2live.core.modifier.ModifierFixAction.PruneOrphanedOverrides -> listOf(
                WorkspaceDocumentOperation("modifier_prune_orphaned_overrides", buildJsonObject {
                    put("id", fix.instanceId)
                }),
            )
            is io.github.psd2live.core.modifier.ModifierFixAction.ExtractManualOverrides -> listOf(
                WorkspaceDocumentOperation("modifier_extract_overrides", buildJsonObject {
                    put("id", fix.instanceId)
                }),
            )
            is io.github.psd2live.core.modifier.ModifierFixAction.RetryEvaluation -> listOf(
                WorkspaceDocumentOperation("modifier_enable", buildJsonObject {
                    put("id", fix.instanceId)
                    put("enabled", true)
                }),
            )
        }
    }

    fun upgradeModifier(instanceId: String, targetVersion: String? = null, onComplete: (String?) -> Unit = {}) {
        val expected = modifierEditState() ?: run { onComplete(tr("modifier.stale")); return }
        val request = buildJsonObject {
            put("instance_id", instanceId)
            targetVersion?.let { put("target_version", it) }
        }
        submit(
            expected,
            tr("modifier.upgrade.history.single"),
            listOf(io.github.psd2live.application.WorkspaceDocumentOperation(io.github.psd2live.application.WorkspaceModifierUpgrade.OPERATION, request)),
        ) { failure ->
            if (failure != null) reportError(failure)
            onComplete(failure)
        }
    }

    fun upgradeAllModifiers(onComplete: (String?) -> Unit = {}) {
        val expected = modifierEditState() ?: run { onComplete(tr("modifier.stale")); return }
        val request = buildJsonObject { put("upgrade_all", true) }
        submit(
            expected,
            tr("modifier.upgrade.history.all"),
            listOf(io.github.psd2live.application.WorkspaceDocumentOperation(io.github.psd2live.application.WorkspaceModifierUpgrade.OPERATION, request)),
        ) { failure ->
            if (failure != null) {
                reportError(failure)
            } else {
                val afterStack = state().rigEdits.modifierStack?.let(io.github.psd2live.core.modifier.RigModifierStack::fromJson)
                val remaining = afterStack?.let { io.github.psd2live.application.WorkspaceModifierUpgrade.detect(it) }.orEmpty()
                if (remaining.isNotEmpty()) {
                    reportError(tr("modifier.upgrade.partialSkipped", remaining.size))
                }
            }
            onComplete(failure)
        }
    }

    fun dismissLegacyConversionPreview() {
        legacyPreviewSequence++
        legacyPreviewJob?.cancel()
        legacyConversionPreview = null
    }

    fun dismissLegacyConversionPreviewIfStale(projectId: String?, generation: Long, historyHead: String?) {
        val active = legacyConversionPreview ?: return
        if (!active.matches(projectId, generation, historyHead)) {
            dismissLegacyConversionPreview()
        }
    }

    fun requestLegacyConversion(mode: String = "stack") {
        val workspace = readPort() ?: return
        val origin = modifierEditOrigin() ?: return
        val expected = modifierEditState(origin) ?: return
        legacyPreviewJob?.cancel()
        val sequence = ++legacyPreviewSequence
        legacyConversionPreview = LegacyConversionPreview(state = expected, mode = mode, origin = origin, loading = true)
        legacyPreviewJob = scope.launch {
            try {
                val report = runInterruptible(Dispatchers.Default) {
                    workspace.captureQueries().modifierConvertPreview(mode) {
                        if (Thread.currentThread().isInterrupted) {
                            throw kotlinx.coroutines.CancellationException("Legacy conversion preview cancelled")
                        }
                    }
                }
                if (sequence != legacyPreviewSequence) return@launch
                val token = report.getValue("state").jsonPrimitive.content
                val currentHead = state().historySnapshot?.headNodeId
                if (token != expected || origin.projectId != state().projectId ||
                    origin.generation != state().projectOpenGeneration || origin.historyHead != currentHead) {
                    legacyConversionPreview = null
                    reportError(tr("modifier.stale"))
                    return@launch
                }
                val exact = report.getValue("exact_match").jsonPrimitive.boolean
                val count = report.getValue("modifier_count").jsonPrimitive.int
                val fields = report.getValue("fields").jsonArray.map { it.jsonPrimitive.content }
                val objects = report.getValue("objects").jsonObject
                if (exact) {
                    legacyConversionPreview = null
                    editModifier("modifier_convert", buildJsonObject { put("mode", mode) }, expectedState = expected)
                } else {
                    legacyConversionPreview = LegacyConversionPreview(
                        state = expected,
                        mode = mode,
                        origin = origin,
                        loading = false,
                        exactMatch = false,
                        modifierCount = count,
                        fields = fields,
                        objects = objects,
                    )
                }
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                if (sequence == legacyPreviewSequence) {
                    val current = state()
                    val matchesOrigin = origin.projectId == current.projectId &&
                        origin.generation == current.projectOpenGeneration &&
                        origin.historyHead == current.historySnapshot?.headNodeId
                    legacyConversionPreview = if (!matchesOrigin) null else LegacyConversionPreview(
                        state = expected,
                        mode = mode,
                        origin = origin,
                        loading = false,
                        exactMatch = false,
                        error = failure.message ?: failure.javaClass.simpleName,
                    )
                }
            }
        }
    }

    fun commitLegacyConversion(mode: String, acceptDifferences: Boolean) {
        val preview = legacyConversionPreview
        if (preview != null) {
            val current = state()
            if (!preview.matches(current.projectId, current.projectOpenGeneration, current.historySnapshot?.headNodeId)) {
                dismissLegacyConversionPreview()
                reportError(tr("modifier.stale"))
                return
            }
        }
        val token = preview?.state ?: modifierEditState() ?: return
        dismissLegacyConversionPreview()
        editModifier("modifier_convert", buildJsonObject {
            put("mode", mode)
            if (acceptDifferences) put("accept_differences", true)
        }, expectedState = token)
    }

    override fun close() {
        dismissModifierAddition()
        dismissLegacyConversionPreview()
    }
}
