/** Replaces a workspace modifier stack with a preset template and remaps entity IDs structurally. */
package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.project.*
import kotlinx.serialization.json.*
import io.github.psd2live.document.settings.WorkspaceSettingsCodec

/** Whole replacement is prepared inside the existing document candidate/CAS transaction. */
object WorkspacePresetSwitch {
    /** JSON object fields whose direct keys are user/rig entity IDs (values recurse with parentField = null). */
    private val ID_KEYED_MAP_FIELDS = setOf(
        "receiversByCaster",
        "input_ranges",
        "vertex_counts",
        "offsets",
        "limits",
        "key",
        "from",
    )

    /** JSON object fields whose direct keys are entity IDs while values are non-ID display strings preserved verbatim. */
    private val ID_KEYED_LITERAL_VALUE_MAP_FIELDS = setOf(
        "output_names",
    )

    /** JSON object fields whose keys and values are both non-ID schema/enum/label literals preserved verbatim. */
    private val LITERAL_MAP_FIELDS = setOf(
        "groups",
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
        val cleared = previous.instances.fold(previous) { stack, entry -> stack.remove(entry.id) }
            .copy(
                organization = null,
                meshOnlyExport = false,
                appliedCapabilities = emptyList(),
                appliedChannels = emptyMap(),
                appliedSourceBounds = emptyMap(),
                appliedLayers = emptySet(),
            )
        if (preset.baseline == "empty") {
            return document.copy(
                rigEdits = document.rigEdits.copy(
                    modifierStack = cleared.copy(retiredIds = emptySet(), overrides = emptyMap()).toJson(),
                ),
            )
        }
        require(previous.instances.isEmpty() ||
            (previous.appliedCapabilities.isEmpty() && previous.appliedChannels.isEmpty() &&
                previous.appliedSourceBounds.isEmpty() && previous.appliedLayers.isEmpty())) {
            "Applied preset content already exists; switch presets before applying them"
        }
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
    fun instantiate(preset: WorkspaceModelPresetEntry, cleared: RigModifierStack, model: RigPreviewModel): RigModifierStack {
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
         * - Preserves fixed schema property keys (never remaps property names unless at a known ID-keyed map level).
         * - Never propagates ID-keyed map state down into descendant fixed-schema objects.
         * - Preserves display names, enum discriminators, operation codes, and CSS colors ([NON_REFERENCE_STRING_FIELDS]).
         * - Splits composite `meshA|meshB` keys in `glue_roles` and preserves enum values; preserves `output_names`/`groups` values.
         * - Remaps only outer layer-ID keys in `eyeParts`, leaving component overrides and their schema keys untouched.
         */
        fun migrateFieldValue(parentField: String?, value: JsonElement): JsonElement = when (value) {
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
                        if (subObj is JsonObject) migrateFieldValue(parentField = null, value = subObj) else subObj
                    })
                } else if (parentField == "eyeParts") {
                    // `eyeParts[layerId][componentId] = { sourceStamp, side, region, primitive, contacts, path }`
                    val mapped = LinkedHashMap<String, JsonElement>(value.size)
                    for ((layerKey, componentMap) in value) {
                        mapped[remap(layerKey)] = componentMap
                    }
                    JsonObject(mapped)
                } else if (parentField == "glue_roles") {
                    // `glue_roles["meshA|meshB"] = "seam" | "stitch" | ...`
                    val mapped = LinkedHashMap<String, JsonElement>(value.size)
                    for ((compositeKey, roleValue) in value) {
                        val remappedKey = compositeKey.split('|').joinToString("|") { part -> remap(part) }
                        mapped[remappedKey] = roleValue
                    }
                    JsonObject(mapped)
                } else if (parentField in LITERAL_MAP_FIELDS) {
                    // Keys (e.g. simulation VertexGroupKind) and values (vertex group names) are non-ID literals.
                    value
                } else if (parentField in ID_KEYED_LITERAL_VALUE_MAP_FIELDS) {
                    // Keys are entity IDs; values are human display names or group labels preserved verbatim.
                    val mapped = LinkedHashMap<String, JsonElement>(value.size)
                    for ((key, literalVal) in value) {
                        mapped[remap(key)] = literalVal
                    }
                    JsonObject(mapped)
                } else if (parentField == "outputAliases") {
                    // Keys are local slot names; values are generated entity IDs.
                    val mapped = LinkedHashMap<String, JsonElement>(value.size)
                    for ((slotKey, targetId) in value) {
                        mapped[slotKey] = migrateFieldValue(parentField = null, value = targetId)
                    }
                    JsonObject(mapped)
                } else {
                    val mapKeysAreIds = parentField in ID_KEYED_MAP_FIELDS ||
                        (parentField == "outputs" && value.values.all { it is JsonObject })
                    val mapped = LinkedHashMap<String, JsonElement>(value.size)
                    for ((key, child) in value) {
                        val nextKey = if (mapKeysAreIds) remap(key) else key
                        val nextVal = when {
                            !mapKeysAreIds && (key == "scaffold" || key == "base") && child is JsonPrimitive && child.isString ->
                                JsonPrimitive(provider(child.content))
                            !mapKeysAreIds && key in NON_REFERENCE_STRING_FIELDS -> child
                            !mapKeysAreIds && key in NON_REFERENCE_ARRAY_FIELDS -> child
                            else -> migrateFieldValue(if (mapKeysAreIds) null else key, child)
                        }
                        mapped[nextKey] = nextVal
                    }
                    JsonObject(mapped)
                }
            }
            is JsonArray -> {
                if (parentField in NON_REFERENCE_ARRAY_FIELDS) value
                else JsonArray(value.map { elem -> migrateFieldValue(parentField, elem) })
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
}
