package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.project.*
import kotlinx.serialization.json.*

/** Whole replacement is prepared inside the existing document candidate/CAS transaction. */
internal object WorkspacePresetSwitch {
    /** JSON object fields whose keys are user/rig entity IDs (rather than fixed schema property names). */
    private val ID_KEYED_MAP_FIELDS = setOf(
        "receiversByCaster",
        "groups",
        "glue_roles",
        "input_ranges",
        "output_names",
        "vertex_counts",
        "offsets",
        "limits",
        "key",
        "from",
        "eyeParts",
        "outputAliases",
    )

    /** String fields holding display text, enum constants, CSS colors, or operation codes that must never be ID-remapped. */
    private val NON_REFERENCE_STRING_FIELDS = setOf(
        "name",
        "op",
        "action",
        "kind",
        "type",
        "mode",
        "style",
        "colorMode",
        "customColor",
        "colorOverride",
        "compositeMode",
        "placement",
        "proxy",
        "method",
        "channel",
        "reason",
        "file",
        "fileStem",
        "group",
        "exportGroup",
        "fingerprint",
    )

    /** Array fields holding display names rather than entity IDs. */
    private val NON_REFERENCE_ARRAY_FIELDS = setOf(
        "names",
    )

    fun apply(document: WorkspaceDocument, id: String, work: WorkspaceRasterWork, model: RigPreviewModel? = null,
              richness: String? = null, draftInputs: WorkspaceModifierDraftInputs? = null, skeleton: Boolean = false): WorkspaceDocument {
        val preset = WorkspaceModelPresetLibrary.shared.get(id)
        val previous = document.rigEdits.modifierStack?.let(RigModifierStack::fromJson) ?: run {
            require(preset.baseline in setOf("modern", "legacy")) { "Choose a complete preset when upgrading a legacy project" }
            require(document.rigEdits.interiorEffects.isEmpty()) { "Apply interior effects before upgrading a legacy project" }
            RigModifierStack()
        }
        require(previous.appliedNodes.isEmpty()) { "Applied content remains at its authored position; apply its prefix before switching presets" }
        require(previous.overrides.values.all { it.isEmpty() }) {
            "Preset content has authored overrides. Apply the affected presets before switching the complete preset."
        }
        val cleared = previous.instances.fold(previous) { stack, entry -> stack.remove(entry.id) }.copy(organization = null, meshOnlyExport = false)
        if (preset.baseline == "empty") return document.copy(rigEdits = document.rigEdits.copy(modifierStack = cleared.toJson()))
        require(previous.appliedCapabilities.isEmpty()) { "Applied preset content already exists; switch presets before applying them" }
        if (preset.stack != null) {
            val next = instantiate(preset, cleared, requireNotNull(model))
            val candidate = document.copy(rigEdits = document.rigEdits.copy(modifierStack = next.toJson()))
            return WorkspaceModifierSimulation.prepare(candidate, work)
        }
        val config = WorkspacePresetBaseline.configure(document.config(), preset)
        val candidate = document.copy(settings = WorkspaceSettingsCodec.encode(config),
            rigEdits = document.rigEdits.copy(modifierStack = cleared.toJson(), swingEdits = emptyList(), simEdits = emptyList()))
        val initialized = WorkspacePresetInitialization.create(candidate, work, preset.choices.copy(skeleton = skeleton || preset.choices.skeleton), richness ?: preset.richness, draftInputs)
        val stack = RigModifierStack.fromJson(requireNotNull(initialized.rigEdits.modifierStack))
        val named = stack.copy(instances = stack.instances.map { it.copy(presetGroup = id) })
        val dynamics = if (document.rigEdits.swingEdits.isEmpty() && document.rigEdits.simEdits.isEmpty()) named
            else WorkspaceModifierConversion.dynamics(requireNotNull(model), named)
        val result = initialized.copy(rigEdits = initialized.rigEdits.copy(modifierStack = dynamics.toJson()))
        return if (dynamics == named) result else WorkspaceModifierSimulation.prepare(result, work)
    }

    /** Resolve only exact references or unique names; ambiguous or missing targets never silently widen scope. */
    internal fun instantiate(preset: WorkspaceModelPresetEntry, cleared: RigModifierStack, model: RigPreviewModel): RigModifierStack {
        val template = RigModifierStack.fromJson(requireNotNull(preset.stack))
        val puppet = model.authored.rig.puppet
        val meshNames = puppet.drawables.associate { it.id.raw to it.name }
        val deformerNames = puppet.deformers.associate { it.id.raw to it.name }
        val partNames = puppet.parts.associate { it.id.raw to it.name }
        val layerNames = model.analysis.source.layers.associate { it.id.raw to it.name }
        val targetIds = mutableMapOf<String, String>()
        val ids = mutableMapOf<String, String>()
        var reserved = cleared
        for (entry in template.instances) {
            reserved = reserved.add(entry.type, entry.version, entry.targets, entry.config, preset.id)
            ids[entry.id] = reserved.instances.last().id
        }
        for (retired in template.retiredIds) {
            var sequence = reserved.nextId
            while ("m$sequence" in reserved.retiredIds || reserved.instances.any { it.id == "m$sequence" }) sequence = Math.addExact(sequence, 1)
            val id = "m$sequence"
            ids[retired] = id
            reserved = reserved.copy(retiredIds = reserved.retiredIds + id, nextId = Math.addExact(sequence, 1))
        }
        val aliases = template.instances.flatMap { entry -> entry.outputAliases.entries.mapNotNull { (local, old) ->
            if (local.startsWith("parameter-folder:")) null
            else old to entry.copy(id = ids.getValue(entry.id), outputAliases = emptyMap()).outputId(local)
        } }.toMap()
        val generatedOwner = Regex("modifier:(" + ids.keys.joinToString("|") { Regex.escape(it) } + "):")
        fun generated(value: String): String {
            aliases[value]?.let { return it }
            if (value.startsWith("modifier:")) ids[value.removePrefix("modifier:")]?.let { return "modifier:$it" }
            return generatedOwner.replace(value) { match -> "modifier:${ids.getValue(match.groupValues[1])}:" }
        }
        for (entry in template.instances) for (target in entry.targets) {
            if (generated(target.id) != target.id) continue
            val candidates = when (target.kind) {
                "mesh" -> meshNames
                "deformer" -> deformerNames
                "part" -> partNames
                "layer" -> layerNames
                else -> emptyMap()
            }
            if (target.id in candidates) targetIds[target.id] = target.id
            else {
                val name = preset.targetNames[target.id]
                val matches = candidates.filterValues { name != null && it == name }.keys
                require(matches.size == 1) { "Preset target cannot be resolved uniquely: ${name ?: target.id} (${target.kind})" }
                targetIds[target.id] = matches.single()
            }
        }
        fun remap(value: String): String {
            targetIds[value]?.let { return it }
            val kind = value.substringBefore(':')
            if (kind in setOf("mesh", "warp", "rotation", "parameter", "part", "deformer", "layer") && ':' in value) {
                val id = value.substringAfter(':')
                return "$kind:${targetIds[id] ?: generated(id)}"
            }
            return generated(value)
        }
        fun provider(id: String): String = requireNotNull(ids[id]) { "Preset depends on an external modifier: $id" }

        /**
         * Schema-aware structural JSON remapper:
         * - Preserves fixed schema property keys (never remaps property names unless inside an explicit [ID_KEYED_MAP_FIELDS] map).
         * - Preserves display names, enum discriminators, operation codes, and CSS colors ([NON_REFERENCE_STRING_FIELDS]).
         * - Remaps typed target, parameter, deformer, mesh, and modifier-owned output IDs deterministically.
         */
        fun migrateFieldValue(parentField: String?, value: JsonElement, insideIdKeyedMap: Boolean = false): JsonElement = when (value) {
            is JsonObject -> {
                if (parentField == "targets" && value.keys.containsAll(listOf("kind", "id")) && value["id"] is JsonPrimitive) {
                    // Typed ModifierTarget `{ "kind": "mesh", "id": "..." }`
                    val mapped = LinkedHashMap<String, JsonElement>(value.size)
                    for ((k, v) in value) {
                        mapped[k] = if (k == "id" && v is JsonPrimitive && v.isString) JsonPrimitive(remap(v.content)) else v
                    }
                    JsonObject(mapped)
                } else if (parentField == "dependencies") {
                    JsonObject(value.mapValues { (_, child) ->
                        if (child is JsonPrimitive && child.isString) JsonPrimitive(provider(child.content)) else child
                    })
                } else if (parentField == "subConfigs") {
                    JsonObject(value.mapValues { (_, subObj) ->
                        migrateSubConfig(subObj.jsonObject, ::migrateFieldValue, ::provider)
                    })
                } else {
                    val mapKeysAreIds = insideIdKeyedMap ||
                        parentField in ID_KEYED_MAP_FIELDS ||
                        (parentField == "outputs" && value.values.all { it is JsonObject })
                    val mapped = LinkedHashMap<String, JsonElement>(value.size)
                    for ((key, child) in value) {
                        val nextKey = if (mapKeysAreIds) remap(key) else key
                        val nextVal = when {
                            !mapKeysAreIds && (key == "scaffold" || key == "base") && child is JsonPrimitive && child.isString ->
                                JsonPrimitive(provider(child.content))
                            !mapKeysAreIds && key in NON_REFERENCE_STRING_FIELDS -> child
                            !mapKeysAreIds && key in NON_REFERENCE_ARRAY_FIELDS -> child
                            else -> migrateFieldValue(if (mapKeysAreIds) parentField else key, child, insideIdKeyedMap = false)
                        }
                        mapped[nextKey] = nextVal
                    }
                    JsonObject(mapped)
                }
            }
            is JsonArray -> {
                if (parentField in NON_REFERENCE_ARRAY_FIELDS) value
                else JsonArray(value.map { elem -> migrateFieldValue(parentField, elem, insideIdKeyedMap = false) })
            }
            is JsonPrimitive -> {
                if (value.isString && parentField !in NON_REFERENCE_STRING_FIELDS) {
                    JsonPrimitive(remap(value.content))
                } else value
            }
        }

        fun configuration(config: JsonObject): JsonObject =
            migrateFieldValue(parentField = null, value = config).jsonObject

        val instances = template.instances.map { entry ->
            val resolvedVersion = BuiltinModifierPlugins.resolveVersion(entry.type, entry.version, entry.plugin)
            entry.copy(
                version = resolvedVersion,
                plugin = entry.plugin ?: BuiltinModifierPlugins.reference(entry.type, resolvedVersion),
                id = ids.getValue(entry.id), presetGroup = preset.id, inputFingerprint = null, outputAliases = emptyMap(),
                targets = entry.targets.map { it.copy(id = remap(it.id)) }, config = configuration(entry.config),
                parameterProviders = entry.parameterProviders.map { (parameter, sourceProvider) -> remap(parameter) to provider(sourceProvider) }.toMap(),
            )
        }
        val tree = template.organization?.map { node -> node.copy(id = ids[node.id] ?: node.id) }
        return reserved.copy(instances = instances, organization = tree, meshOnlyExport = template.meshOnlyExport,
            overrides = reserved.overrides + template.overrides.map { (id, commands) ->
                provider(id) to commands.map { command ->
                    val remapped = migrateFieldValue(parentField = null, value = command).jsonObject.toMutableMap()
                    command["providers"]?.jsonArray?.let { providers ->
                        remapped["providers"] = JsonArray(providers.map { JsonPrimitive(provider(it.jsonPrimitive.content)) })
                    }
                    JsonObject(remapped)
                }
            },
            initializationFailures = template.initializationFailures.mapKeys { provider(it.key) },
            retryRevisions = template.retryRevisions.mapKeys { provider(it.key) }).also { stack ->
            RigModifierAlgorithms.evaluator().validateOrder(stack)
            RigModifierOrganization.validate(stack, RigModifierOrganization.nodes(stack))
        }
    }

    private fun migrateSubConfig(
        subConfig: JsonObject,
        migrateField: (String?, JsonElement, Boolean) -> JsonElement,
        provider: (String) -> String,
    ): JsonObject {
        val remapped = migrateField(null, subConfig, false).jsonObject.toMutableMap()
        for (key in listOf("scaffold", "base")) {
            subConfig[key]?.jsonPrimitive?.contentOrNull?.let { remapped[key] = JsonPrimitive(provider(it)) }
        }
        subConfig["dependencies"]?.jsonObject?.let { deps ->
            remapped["dependencies"] = JsonObject(deps.mapValues { JsonPrimitive(provider(it.value.jsonPrimitive.content)) })
        }
        return JsonObject(remapped)
    }
}
