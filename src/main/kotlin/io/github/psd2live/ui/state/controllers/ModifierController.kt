/** Modifier stack addition, order hierarchy, parameter rebinding, upgrade, and legacy conversion controller. */
package io.github.psd2live.ui.state

import androidx.compose.runtime.*
import io.github.psd2live.application.WorkspaceReadPort
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.core.modifier.*
import io.github.psd2live.i18n.tr
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Visual hierarchy metadata for one modifier row in Order mode. */
internal data class ModifierOrderRowMeta(
    val instanceId: String,
    val role: ModifierRole,
    val activeUpstreamHostId: String?,
    val indentedUnderHost: Boolean,
)

/** Computes Host / Add-on / Effect hierarchy for Order-tab rendering without mutating stack order. */
internal object ModifierOrderHierarchy {
    fun compute(
        stack: RigModifierStack,
        registry: RigModifierRegistry = RigModifierAlgorithms.registry,
    ): Map<String, ModifierOrderRowMeta> {
        if (stack.instances.isEmpty()) return emptyMap()
        val rolesById = HashMap<String, ModifierRole>(stack.instances.size)
        for (inst in stack.instances) {
            rolesById[inst.id] = ModifierRole.forInstance(inst, stack, registry)
        }
        val result = LinkedHashMap<String, ModifierOrderRowMeta>(stack.instances.size)
        for ((index, instance) in stack.instances.withIndex()) {
            val role = rolesById.getValue(instance.id)
            val hostId = if (role == ModifierRole.HOST_ADDON) {
                resolveActiveUpstreamHost(stack, index, instance, rolesById, registry)
            } else {
                null
            }
            result[instance.id] = ModifierOrderRowMeta(
                instanceId = instance.id,
                role = role,
                activeUpstreamHostId = hostId,
                indentedUnderHost = role == ModifierRole.HOST_ADDON && hostId != null,
            )
        }
        return result
    }

    private fun resolveActiveUpstreamHost(
        stack: RigModifierStack,
        index: Int,
        instance: RigModifierInstance,
        rolesById: Map<String, ModifierRole>,
        registry: RigModifierRegistry,
    ): String? {
        val prefix = stack.instances.subList(0, index)
        val definition = stack.appliedNodes[instance.id]?.definition(instance)
            ?: registry.definitionOrNull(instance)
            ?: registry.defaultDefinition(instance.type)
        val explicitProviders = definition?.let { runCatching { it.providers(instance) }.getOrDefault(emptyMap()) }.orEmpty()
        val nonScaffoldRequired = definition?.requires.orEmpty().filterNot { it == RigSourceModifiers.SCAFFOLD }
        val explicitBaseId = instance.config["base"]?.jsonPrimitive?.contentOrNull
        val explicitScaffoldId = instance.config["scaffold"]?.jsonPrimitive?.contentOrNull
        val targetSet = instance.targets.toSet()

        fun isActiveHost(prev: RigModifierInstance): Boolean =
            prev.enabled && rolesById[prev.id] == ModifierRole.SCAFFOLD_AND_HOST

        fun providesCapability(prev: RigModifierInstance, cap: String): Boolean =
            stack.appliedNodes[prev.id]?.capability?.let { registry.provides(it, cap) }
                ?: registry.provides(prev, cap)

        // 1. Prefer an explicit non-scaffold base host if configured and active upstream.
        if (explicitBaseId != null) {
            val baseHost = prefix.lastOrNull { it.id == explicitBaseId && isActiveHost(it) }
            return baseHost?.id
        }

        // 2. If the add-on requires non-scaffold host capabilities (e.g. eye.base / eye/fitted), bind to that active upstream host.
        if (nonScaffoldRequired.isNotEmpty()) {
            for (cap in nonScaffoldRequired) {
                val explicitId = explicitProviders[cap]
                val match = prefix.lastOrNull { prev ->
                    isActiveHost(prev) &&
                        providesCapability(prev, cap) &&
                        (explicitId == null || prev.id == explicitId) &&
                        (targetSet.isEmpty() || prev.targets.any(targetSet::contains))
                }
                if (match != null) return match.id
            }
            return null
        }

        // 3. Otherwise, bind to an explicit or active upstream scaffold host.
        if (explicitScaffoldId != null) {
            return prefix.lastOrNull { it.id == explicitScaffoldId && isActiveHost(it) }?.id
        }
        val scaffoldReq = RigSourceModifiers.SCAFFOLD in definition?.requires.orEmpty()
        if (scaffoldReq) {
            return prefix.lastOrNull { prev ->
                isActiveHost(prev) &&
                    providesCapability(prev, RigSourceModifiers.SCAFFOLD) &&
                    (targetSet.isEmpty() || prev.targets.any(targetSet::contains))
            }?.id
        }
        return null
    }
}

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

    fun rebindParameterInput(
        instance: RigModifierInstance,
        oldParamId: String,
        newParamId: String,
        onComplete: (String?) -> Unit = {},
    ) {
        val request = buildParameterRebindRequest(instance, oldParamId, newParamId)
        if (request == null) {
            onComplete(null)
            return
        }
        editModifier("modifier_update", request, onComplete = onComplete)
    }

    companion object {
        private val DIRECT_PARAMETER_CONFIG_KEYS = setOf(
            "parameter",
            "parameterId",
            "parameter_id",
            "param",
            "paramId",
            "param_id",
            "inputParam",
            "input_param",
            "inputParameter",
            "input_parameter",
            "driver",
            "driverParam",
            "driver_param",
            "driverParameter",
            "driver_parameter",
        )

        private val PARAMETER_LIST_CONFIG_KEYS = setOf(
            "parameters",
            "parameterIds",
            "parameter_ids",
            "inputParameters",
            "input_parameters",
        )

        private val PARAMETER_MAP_CONFIG_KEYS = setOf(
            "parameters",
            "inputParameters",
            "input_parameters",
            "paramBindings",
            "parameterBindings",
            "parameter_bindings",
        )

        private fun JsonElement?.stringOrNull(): String? =
            (this as? JsonPrimitive)?.takeIf { it.isString }?.content

        /** True when [paramId] matches at least one rebindable input parameter reference in [config]. */
        internal fun canRebindParameterInConfig(config: JsonObject, paramId: String): Boolean {
            if (paramId.isBlank()) return false
            if ((config["inputs"] as? JsonArray).orEmpty().any { (it as? JsonObject)?.get("parameter").stringOrNull() == paramId }) {
                return true
            }
            if ((config["static_inputs"] as? JsonArray).orEmpty().any { it.stringOrNull() == paramId }) {
                return true
            }
            if ((config["curves"] as? JsonArray).orEmpty().any { (it as? JsonObject)?.get("parameter").stringOrNull() == paramId }) {
                return true
            }
            if ((config["motions"] as? JsonArray).orEmpty().any { motion ->
                    ((motion as? JsonObject)?.get("parameters") as? JsonArray).orEmpty().any { it.stringOrNull() == paramId }
                }
            ) {
                return true
            }
            for (key in DIRECT_PARAMETER_CONFIG_KEYS) {
                if (config[key].stringOrNull() == paramId) return true
            }
            for (key in PARAMETER_LIST_CONFIG_KEYS) {
                if ((config[key] as? JsonArray).orEmpty().any { it.stringOrNull() == paramId }) return true
            }
            for (key in PARAMETER_MAP_CONFIG_KEYS) {
                val obj = config[key] as? JsonObject ?: continue
                if (obj.values.any { it.stringOrNull() == paramId }) return true
            }
            return false
        }

        /** Returns other parameter IDs already bound in unique parameter slots alongside [oldParamId]. */
        internal fun conflictingRebindParameters(config: JsonObject, oldParamId: String): Set<String> {
            if (oldParamId.isBlank()) return emptySet()
            val conflicts = LinkedHashSet<String>()
            val inputs = (config["inputs"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("parameter").stringOrNull() }
            if (oldParamId in inputs) conflicts += inputs.filter { it != oldParamId }

            val staticInputs = (config["static_inputs"] as? JsonArray).orEmpty().mapNotNull { it.stringOrNull() }
            if (oldParamId in staticInputs) conflicts += staticInputs.filter { it != oldParamId }

            val curves = (config["curves"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("parameter").stringOrNull() }
            if (oldParamId in curves) conflicts += curves.filter { it != oldParamId }

            val swingParams = (config["motions"] as? JsonArray).orEmpty().flatMap { motion ->
                ((motion as? JsonObject)?.get("parameters") as? JsonArray).orEmpty().mapNotNull { it.stringOrNull() }
            }
            if (oldParamId in swingParams) conflicts += swingParams.filter { it != oldParamId }

            for (key in PARAMETER_LIST_CONFIG_KEYS) {
                val items = (config[key] as? JsonArray).orEmpty().mapNotNull { it.stringOrNull() }
                if (oldParamId in items) conflicts += items.filter { it != oldParamId }
            }
            return conflicts
        }

        /**
         * Safely rebinds matching input parameter references from [oldParamId] to [newParamId] in [config],
         * preserving all unrelated keys untouched. Returns null when no rebindable field matches,
         * when [oldParamId] == [newParamId], or when rebinding would violate a unique-parameter constraint.
         */
        internal fun rebindParameterInConfig(
            config: JsonObject,
            oldParamId: String,
            newParamId: String,
        ): JsonObject? {
            if (oldParamId.isBlank() || newParamId.isBlank() || oldParamId == newParamId) return null
            if (newParamId in conflictingRebindParameters(config, oldParamId)) return null

            val updated = LinkedHashMap<String, JsonElement>(config)
            var changed = false
            var reboundStructuredInput = false
            var reboundMotionCurve = false

            // 1. Structured physics / simulation inputs array: [{ "parameter": "..." }]
            (config["inputs"] as? JsonArray)?.let { arr ->
                var localChanged = false
                val nextArr = arr.map { el ->
                    val obj = el as? JsonObject ?: return@map el
                    if (obj["parameter"].stringOrNull() == oldParamId) {
                        localChanged = true
                        JsonObject(obj + ("parameter" to JsonPrimitive(newParamId)))
                    } else {
                        el
                    }
                }
                if (localChanged) {
                    updated["inputs"] = JsonArray(nextArr)
                    changed = true
                    reboundStructuredInput = true
                }
            }

            // 2. Simulation static_inputs array: ["Param..."]
            (config["static_inputs"] as? JsonArray)?.let { arr ->
                var localChanged = false
                val nextArr = arr.map { el ->
                    if (el.stringOrNull() == oldParamId) {
                        localChanged = true
                        JsonPrimitive(newParamId)
                    } else {
                        el
                    }
                }
                if (localChanged) {
                    updated["static_inputs"] = JsonArray(nextArr)
                    changed = true
                    reboundStructuredInput = true
                }
            }

            // Companion simulation fields when an input was rebound: force_inputs & input_ranges.
            if (reboundStructuredInput) {
                (config["force_inputs"] as? JsonArray)?.let { arr ->
                    if (arr.any { it.stringOrNull() == oldParamId }) {
                        val seen = LinkedHashSet<String>()
                        val nextArr = ArrayList<JsonElement>(arr.size)
                        for (el in arr) {
                            val raw = el.stringOrNull()
                            if (raw != null) {
                                val mapped = if (raw == oldParamId) newParamId else raw
                                if (seen.add(mapped)) nextArr += JsonPrimitive(mapped)
                            } else {
                                nextArr += el
                            }
                        }
                        updated["force_inputs"] = JsonArray(nextArr)
                    }
                }
                (config["input_ranges"] as? JsonObject)?.let { ranges ->
                    if (oldParamId in ranges && newParamId !in ranges) {
                        val nextRanges = LinkedHashMap<String, JsonElement>(ranges.size)
                        for ((k, v) in ranges) {
                            nextRanges[if (k == oldParamId) newParamId else k] = v
                        }
                        updated["input_ranges"] = JsonObject(nextRanges)
                    }
                }
            }

            // 3. Structured motion curves array: [{ "parameter": "..." }]
            (config["curves"] as? JsonArray)?.let { arr ->
                var localChanged = false
                val nextArr = arr.map { el ->
                    val obj = el as? JsonObject ?: return@map el
                    if (obj["parameter"].stringOrNull() == oldParamId) {
                        localChanged = true
                        JsonObject(obj + ("parameter" to JsonPrimitive(newParamId)))
                    } else {
                        el
                    }
                }
                if (localChanged) {
                    updated["curves"] = JsonArray(nextArr)
                    changed = true
                    reboundMotionCurve = true
                }
            }

            // Companion motion fields when a curve parameter was rebound: captured_ranges & parameter_roles.
            if (reboundMotionCurve) {
                (config["captured_ranges"] as? JsonObject)?.let { ranges ->
                    if (oldParamId in ranges && newParamId !in ranges) {
                        val nextRanges = LinkedHashMap<String, JsonElement>(ranges.size)
                        for ((k, v) in ranges) {
                            nextRanges[if (k == oldParamId) newParamId else k] = v
                        }
                        updated["captured_ranges"] = JsonObject(nextRanges)
                    }
                }
                (config["parameter_roles"] as? JsonObject)?.let { roles ->
                    var rolesChanged = false
                    val nextRoles = LinkedHashMap<String, JsonElement>(roles.size)
                    for ((roleName, rawIds) in roles) {
                        val idArr = rawIds as? JsonArray
                        if (idArr != null && idArr.any { it.stringOrNull() == oldParamId }) {
                            rolesChanged = true
                            val seen = LinkedHashSet<String>()
                            val remapped = ArrayList<JsonElement>(idArr.size)
                            for (el in idArr) {
                                val raw = el.stringOrNull()
                                if (raw != null) {
                                    val mapped = if (raw == oldParamId) newParamId else raw
                                    if (seen.add(mapped)) remapped += JsonPrimitive(mapped)
                                } else {
                                    remapped += el
                                }
                            }
                            nextRoles[roleName] = JsonArray(remapped)
                        } else {
                            nextRoles[roleName] = rawIds
                        }
                    }
                    if (rolesChanged) {
                        updated["parameter_roles"] = JsonObject(nextRoles)
                    }
                }
            }

            // 4. Structured swing motions array: [{ "parameters": ["..."] }]
            (config["motions"] as? JsonArray)?.let { arr ->
                var localChanged = false
                val nextArr = arr.map { el ->
                    val obj = el as? JsonObject ?: return@map el
                    val params = obj["parameters"] as? JsonArray ?: return@map el
                    if (params.any { it.stringOrNull() == oldParamId }) {
                        localChanged = true
                        val nextParams = params.map { p ->
                            if (p.stringOrNull() == oldParamId) JsonPrimitive(newParamId) else p
                        }
                        JsonObject(obj + ("parameters" to JsonArray(nextParams)))
                    } else {
                        el
                    }
                }
                if (localChanged) {
                    updated["motions"] = JsonArray(nextArr)
                    changed = true
                }
            }

            // 5. Generic plugin / flat parameter reference keys (allowlisted only).
            for (key in DIRECT_PARAMETER_CONFIG_KEYS) {
                if (config[key].stringOrNull() == oldParamId) {
                    updated[key] = JsonPrimitive(newParamId)
                    changed = true
                }
            }
            for (key in PARAMETER_LIST_CONFIG_KEYS) {
                val arr = config[key] as? JsonArray ?: continue
                if (arr.any { it.stringOrNull() == oldParamId }) {
                    updated[key] = JsonArray(arr.map { el ->
                        if (el.stringOrNull() == oldParamId) JsonPrimitive(newParamId) else el
                    })
                    changed = true
                }
            }
            for (key in PARAMETER_MAP_CONFIG_KEYS) {
                val obj = config[key] as? JsonObject ?: continue
                if (obj.values.any { it.stringOrNull() == oldParamId }) {
                    val nextMap = LinkedHashMap<String, JsonElement>(obj.size)
                    for ((k, v) in obj) {
                        nextMap[k] = if (v.stringOrNull() == oldParamId) JsonPrimitive(newParamId) else v
                    }
                    updated[key] = JsonObject(nextMap)
                    changed = true
                }
            }

            return if (changed) JsonObject(updated) else null
        }

        internal fun buildParameterRebindRequest(
            instance: RigModifierInstance,
            oldParamId: String,
            newParamId: String,
        ): JsonObject? {
            val updatedConfig = rebindParameterInConfig(instance.config, oldParamId, newParamId) ?: return null
            return buildJsonObject {
                put("id", instance.id)
                put("type", instance.type)
                put("config", updatedConfig)
                instance.plugin?.let { plugin ->
                    put("plugin", Json.encodeToJsonElement(ModifierPluginReference.serializer(), plugin))
                }
            }
        }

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
