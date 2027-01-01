/** Defines the immutable rig modifier stack, capability tracking, and target/parameter retargeting. */
package io.github.psd2live.core.modifier

import io.github.psd2live.format.model.Channel
import io.github.psd2live.util.runBestEffort
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.contentOrNull

/** An applied provider remains available to downstream modifiers at the same captured targets. */
@Serializable
data class ModifierCapability(val type: String, val version: Int, val targets: List<ModifierTarget>, val id: String? = null,
    val config: JsonObject = JsonObject(emptyMap()),
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val outputAliases: Map<String, String> = emptyMap(),
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val plugin: ModifierPluginReference? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val provides: Set<String>? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val presetGroup: String? = null)

fun RigModifierInstance.capability(config: JsonObject = this.config, provides: Set<String>? = null) =
    ModifierCapability(type, version, targets, id, config, outputAliases, plugin, provides,
        presetGroup?.takeIf { it.startsWith("shadow:auto_") })

/**
 * Immutable stack state. Retired IDs and overrides survive removal: adding a new instance must never adopt an old
 * instance's dormant edits. Prefix application is the only operation that consumes overrides into ordinary content.
 */
@Serializable
data class RigModifierStack(
    val instances: List<RigModifierInstance> = emptyList(),
    val overrides: Map<String, List<JsonObject>> = emptyMap(),
    val retiredIds: Set<String> = emptySet(),
    val appliedCapabilities: List<ModifierCapability> = emptyList(),
    val nextId: Long = 1,
    /** Preserve the export switches of a converted mesh-only recipe. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val meshOnlyExport: Boolean = false,
    /** Presentation folders and sibling order never change evaluation order. */
    val organization: List<ModifierPanelNode>? = null,
    /** Preparation failures remain visible after saving and reopening. */
    val initializationFailures: Map<String, String> = emptyMap(),
    /** Explicit retries invalidate a suspended runtime result without changing plugin configuration. */
    val retryRevisions: Map<String, Long> = emptyMap(),
    /** Materialized ordinary stages stay at their original evaluation positions. */
    val appliedNodes: Map<String, AppliedModifierNode> = emptyMap(),
    /** Rest bounds that ordinary meshes had before applied modifiers moved them. The remaining modifiers still measure against them. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val appliedSourceBounds: Map<String, ModifierSourceBounds> = emptyMap(),
    /** Source layers that applied modifiers generated. The remaining modifiers do not read them as artwork. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val appliedLayers: Set<String> = emptySet(),
    /** Authored weights changed; retain saved bakes and enabled state until an explicit Bake. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val pendingWeightEdits: Map<String, List<BakedWeightInput>> = emptyMap(),
    /** Channel tracks that applied modifiers left on ordinary meshes. Later modifiers must not take them for the artist's own. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val appliedChannels: Map<String, Set<Channel>> = emptyMap(),
) {
    init {
        require(nextId > 0) { "Invalid modifier ID sequence" }
        require(instances.map { it.id }.distinct().size == instances.size) { "Duplicate modifier instance ID" }
        require(instances.none { it.id in retiredIds }) { "A retired modifier ID cannot be reused" }
        require(overrides.keys.all { id -> id in retiredIds || instances.any { it.id == id } }) { "Override has no modifier owner" }
    }

    /** A solver building its inputs must not replay overrides owned by a later editing stage. */
    fun prefix(end: Int): RigModifierStack {
        val kept = instances.take(end)
        val owners = kept.mapTo(hashSetOf()) { it.id }
        return copy(instances = kept, overrides = overrides.filterKeys { it in owners || it in retiredIds },
            appliedNodes = appliedNodes.filterKeys { it in owners })
    }

    fun peekNextId(id: String? = null): String {
        if (id != null) return id
        var sequence = nextId
        val reserved = instances.mapTo(HashSet()) { it.id } + retiredIds + appliedNodes.keys
        while ("m$sequence" in reserved) sequence = Math.addExact(sequence, 1)
        return "m$sequence"
    }

    fun add(type: String, version: Int, targets: List<ModifierTarget>, config: JsonObject = JsonObject(emptyMap()),
            presetGroup: String? = null, id: String? = null, outputAliases: Map<String, String> = emptyMap(), plugin: ModifierPluginReference? = null): RigModifierStack {
        var sequence = nextId
        val reserved = instances.mapTo(HashSet()) { it.id } + retiredIds + appliedNodes.keys
        while ("m$sequence" in reserved) sequence = Math.addExact(sequence, 1)
        val chosen = id ?: "m$sequence"
        require(chosen !in reserved) { "Modifier ID is already used or retired: $chosen" }
        val entry = RigModifierInstance(chosen, type, version, targets.toList(), config = config, presetGroup = presetGroup,
            outputAliases = outputAliases.toMap(), plugin = plugin ?: BuiltinModifierPlugins.reference(type, version))
        return copy(instances = instances + entry, nextId = Math.addExact(sequence, 1))
    }

    /** True for baked/materialized generator nodes (locked in place), false for explicit manual-adjustment stages. */
    fun isLockedApplied(id: String): Boolean =
        id in appliedNodes && instances.firstOrNull { it.id == id }?.type != ModifierAuthorEdits.TYPE

    fun update(id: String, change: (RigModifierInstance) -> RigModifierInstance): RigModifierStack {
        require(!isLockedApplied(id)) { "Applied content is edited on the canvas, not by changing its generator" }
        val index = index(id)
        val updated = change(instances[index])
        require(updated.id == id && updated.type == instances[index].type && updated.version == instances[index].version &&
            updated.outputAliases == instances[index].outputAliases && updated.plugin == instances[index].plugin) {
            "Updating a modifier cannot change its identity or algorithm version"
        }
        return copy(instances = instances.toMutableList().apply { set(index, updated) },
            pendingWeightEdits = if (updated.config != instances[index].config) pendingWeightEdits - id else pendingWeightEdits,
            initializationFailures = if (updated.enabled && updated != instances[index]) initializationFailures - id else initializationFailures)
    }

    /** Rebind an existing modifier instance to a compatible package revision while preserving identity, config, targets, order, and overrides. */
    fun rebind(id: String, plugin: ModifierPluginReference, version: Int = instances[index(id)].version): RigModifierStack {
        require(id !in appliedNodes) { "Applied content has no running algorithm to replace" }
        val idx = index(id)
        val updated = instances[idx].copy(plugin = plugin, version = version)
        return copy(
            instances = instances.toMutableList().apply { set(idx, updated) },
            pendingWeightEdits = pendingWeightEdits - id,
            initializationFailures = initializationFailures - id,
        )
    }

    fun remove(id: String): RigModifierStack {
        require(!isLockedApplied(id)) { "Applied content is ordinary authored content; delete its objects or undo application" }
        index(id)
        return copy(
            instances = instances.filterNot { it.id == id },
            retiredIds = retiredIds + id,
            appliedNodes = appliedNodes - id,
            pendingWeightEdits = pendingWeightEdits - id,
        )
    }

    /** The index in the resulting list. Validation against providers happens before a candidate is published. */
    fun move(id: String, destination: Int): RigModifierStack {
        require(!isLockedApplied(id)) { "Applied content retains its original evaluation position" }
        require(destination in instances.indices) { "Invalid modifier destination" }
        val entries = instances.toMutableList()
        val entry = entries.removeAt(index(id))
        entries.add(destination, entry)
        return copy(instances = entries)
    }

    fun withOverrides(id: String, commands: List<JsonObject>): RigModifierStack {
        index(id)
        return copy(overrides = if (commands.isEmpty()) overrides - id else overrides + (id to commands.toList()))
    }

    /** The rear slice inherits the source binding. The front follows its deformation through Glue. */
    fun retargetDepthSplit(sourceMesh: String, backMesh: String, sourceLayer: String, backLayer: String,
                           glueKeys: Map<String, String>, frontMesh: String? = null): RigModifierStack = retarget(
        mapOf(ModifierTarget("mesh", sourceMesh) to listOf(ModifierTarget("mesh", backMesh)),
            ModifierTarget("layer", sourceLayer) to listOf(ModifierTarget("layer", backLayer))), glueKeys, depthSplit = true,
        depthFront = frontMesh?.let { ModifierTarget("mesh", it) })

    /** Follow replacements through captured targets. Only one-to-one substitutions can reuse vertex-indexed edits. */
    fun retarget(replacements: Map<ModifierTarget, List<ModifierTarget>>, glueKeys: Map<String, String> = emptyMap(),
                 depthSplit: Boolean = false, depthFront: ModifierTarget? = null): RigModifierStack {
        if (replacements.isEmpty()) return this
        fun retarget(targets: List<ModifierTarget>) = targets.flatMap { replacements[it] ?: listOf(it) }.distinct()
        fun shadowTargets(target: ModifierTarget): List<ModifierTarget> =
            replacements[target]?.let { it + listOfNotNull(depthFront?.takeIf { target.kind == "mesh" }) } ?: listOf(target)
        fun shadowType(type: String) = type == ShadowAlgorithmPlugin.TYPE_CAST || type == ShadowAlgorithmPlugin.TYPE_FORM
        fun retargetShadow(config: JsonObject): JsonObject {
            fun meshIds(id: String): List<String> = shadowTargets(ModifierTarget("mesh", id)).filter { it.kind == "mesh" }.map { it.id }
            fun ids(values: JsonArray) = values.flatMap { entry ->
                (entry as? JsonPrimitive)?.contentOrNull?.let { meshIds(it).map(::JsonPrimitive) } ?: listOf(entry)
            }.distinct()
            return JsonObject(config.mapValues { (key, value) ->
                when {
                    key in listOf("casters", "receivers", "targets") && value is JsonArray -> JsonArray(ids(value))
                    key == "receiversByCaster" && value is JsonObject -> {
                        val pairs = value.entries.flatMap { (caster, receivers) ->
                            val mapped = (receivers as? JsonArray)?.let(::ids).orEmpty()
                            if (mapped.isEmpty()) emptyList() else meshIds(caster).map { it to mapped }
                        }
                        JsonObject(pairs.groupBy({ it.first }, { it.second }).mapValues { (_, groups) ->
                            JsonArray(groups.flatten().distinct())
                        })
                    }
                    else -> value
                }
            })
        }
        val single = replacements.mapNotNull { (from, targets) -> targets.singleOrNull()?.let { from to it } }.toMap()
        val meshes = single.filterKeys { it.kind == "mesh" }.mapKeys { it.key.id }.mapValues { it.value.id }
        val authorNodes = appliedNodes.filter { (id, _) -> instances.any { it.id == id && it.type == ModifierAuthorEdits.TYPE } }
            .filterKeys { id -> instances[index(id)].targets.all { it !in replacements || it in single } &&
                (!depthSplit || overrides[id].orEmpty().none { command -> command["op"] == JsonPrimitive("canvas_topology") &&
                    (command["id"] as? JsonPrimitive)?.contentOrNull in meshes }) }
        fun rewrite(command: JsonObject): JsonObject {
            val target = (command["target"] as? JsonPrimitive)?.contentOrNull
            val id = (command["id"] as? JsonPrimitive)?.contentOrNull
            val kind = target?.substringBefore(':')
            val namespace = if (kind == "warp" || kind == "rotation") "deformer" else kind
            val targetId = target?.substringAfter(':', "")
            val newTarget = if (namespace in setOf("mesh", "deformer", "part", "layer") && !targetId.isNullOrBlank() &&
                targetId.none(Char::isISOControl)) single[ModifierTarget(requireNotNull(namespace), targetId)] else null
            val newId = id?.let(meshes::get)
            return when {
                newTarget != null -> JsonObject(command + ("target" to JsonPrimitive("$kind:${newTarget.id}")))
                newId != null -> JsonObject(command + ("id" to JsonPrimitive(newId)))
                else -> command
            }
        }
        return copy(instances = instances.map { instance ->
            // Applied patches keep their captured inputs. The edit gate rejects changes they cannot replay.
            if (instance.id in appliedNodes && instance.id !in authorNodes) instance
            else {
                val children = instance.config["subConfigs"] as? JsonObject
                val shadow = shadowType(instance.type)
                val config = when {
                    instance.type == "simulation" -> meshes.entries.fold(instance.config) { config, (from, to) ->
                        retargetSimulation(config, from, to, glueKeys)
                    }
                    shadow -> retargetShadow(instance.config)
                    instance.type !in ModifierPartConfig.features || children == null -> instance.config
                    else -> {
                        val updated = children.mapValues { (_, value) ->
                            val child = value as? JsonObject ?: return@mapValues value
                            val targets = child["targets"] as? JsonArray ?: return@mapValues value
                            val before = codec.decodeFromJsonElement<List<ModifierTarget>>(targets)
                            val after = retarget(before)
                            if (after == before) child else JsonObject(child + ("targets" to codec.encodeToJsonElement(after)))
                        }
                        JsonObject(instance.config + ("subConfigs" to JsonObject(updated)))
                    }
                }
                val targets = if (shadow) instance.targets.flatMap(::shadowTargets).distinct() else retarget(instance.targets)
                instance.copy(targets = targets, config = config)
            }
        }, appliedCapabilities = appliedCapabilities.map {
            if (shadowType(it.type)) it.copy(targets = it.targets.flatMap(::shadowTargets).distinct(), config = retargetShadow(it.config))
            else it.copy(targets = retarget(it.targets))
        }, appliedChannels = retargetAppliedChannels(replacements),
            appliedNodes = appliedNodes + authorNodes.mapValues { (_, node) ->
                node.copy(capability = node.capability.copy(targets = retarget(node.capability.targets)))
            },
            overrides = overrides.mapValues { (id, commands) ->
                if (id in appliedNodes && id !in authorNodes) commands else commands.map(::rewrite)
            },
            pendingWeightEdits = if (meshes.isEmpty()) pendingWeightEdits else pendingWeightEdits.mapValues { (_, list) ->
                list.map { item -> meshes[item.mesh]?.let { item.copy(mesh = it) } ?: item }
            },
            // The pieces of a split mesh have no rest bounds of their own from before the apply.
            appliedSourceBounds = appliedSourceBounds.entries.mapNotNull { (id, bounds) ->
                if (ModifierTarget("mesh", id) in replacements) meshes[id]?.let { it to bounds } else id to bounds
            }.toMap(),
        )
    }

    /** Every replacement inherits the tracks of the mesh it stands for. */
    private fun retargetAppliedChannels(replacements: Map<ModifierTarget, List<ModifierTarget>>): Map<String, Set<Channel>> {
        if (appliedChannels.keys.none { ModifierTarget("mesh", it) in replacements }) return appliedChannels
        val result = LinkedHashMap<String, Set<Channel>>()
        for ((mesh, channels) in appliedChannels) {
            val target = ModifierTarget("mesh", mesh)
            for (next in replacements[target] ?: listOf(target)) if (next.kind == "mesh") result.merge(next.id, channels) { a, b -> a + b }
        }
        return result
    }

    /** Forward parameter ID renames across modifier provider maps and embedded physics/swing/motion/simulation configs. */
    fun forwardParameters(parameters: Map<String, String>): RigModifierStack {
        if (parameters.isEmpty()) return this
        fun remapParam(id: String): String = parameters[id] ?: id
        fun forwardPhysicsJson(raw: JsonObject): JsonObject =
            io.github.psd2live.core.RigIdConversion.forward(
                io.github.psd2live.algorithms.physics.RigPhysicsEdit.fromJson(raw),
                parameters,
            ).toJson()
        fun forwardConfig(type: String, config: JsonObject): JsonObject = when (type) {
            "physics" -> runCatching { forwardPhysicsJson(config) }.getOrDefault(config)
            "swing" -> runCatching {
                val sw = io.github.psd2live.algorithms.swing.RigSwingEdit.fromJson(config)
                if (sw.parameterIds.none { it in parameters }) config
                else sw.copy(motions = sw.motions.map { m -> m.copy(parameterIds = m.parameterIds.map(::remapParam)) }).toJson()
            }.getOrDefault(config)
            "motion" -> runCatching {
                val clip = io.github.psd2live.core.MotionClips.fromJson(config)
                val nextCurves = clip.curves.map { c -> if (c.parameterId in parameters) c.copy(parameterId = remapParam(c.parameterId)) else c }
                val nextRanges = clip.capturedRanges.entries.associate { (k, v) -> remapParam(k) to v }
                val nextRoles = clip.parameterRoles.mapValues { (_, ids) -> ids.map(::remapParam) }
                if (nextCurves == clip.curves && nextRanges == clip.capturedRanges && nextRoles == clip.parameterRoles) config
                else io.github.psd2live.core.MotionClips.toJson(clip.copy(curves = nextCurves, capturedRanges = nextRanges, parameterRoles = nextRoles))
            }.getOrDefault(config)
            "simulation" -> forwardSimulationParameters(config, parameters)
            else -> config
        }
        return copy(
            instances = instances.map { instance ->
                if (instance.id in appliedNodes) instance
                else {
                    val nextProviders = if (instance.parameterProviders.keys.none { it in parameters }) instance.parameterProviders
                    else instance.parameterProviders.entries.associate { (k, v) -> remapParam(k) to v }
                    val nextConfig = forwardConfig(instance.type, instance.config)
                    if (nextProviders === instance.parameterProviders && nextConfig === instance.config) instance
                    else instance.copy(parameterProviders = nextProviders, config = nextConfig)
                }
            },
            appliedCapabilities = appliedCapabilities.map { cap ->
                val nextConfig = forwardConfig(cap.type, cap.config)
                if (nextConfig === cap.config) cap else cap.copy(config = nextConfig)
            },
        )
    }

    private fun forwardSimulationParameters(config: JsonObject, parameters: Map<String, String>): JsonObject {
        fun remap(id: String) = parameters[id] ?: id
        val updated = config.toMutableMap()
        (config["inputs"] as? JsonArray)?.let { arr ->
            updated["inputs"] = JsonArray(arr.map { el ->
                val obj = el as? JsonObject ?: return@map el
                val p = (obj["parameter"] as? JsonPrimitive)?.contentOrNull ?: return@map el
                if (p in parameters) JsonObject(obj + ("parameter" to JsonPrimitive(remap(p)))) else el
            })
        }
        (config["input_ranges"] as? JsonObject)?.let { ranges ->
            if (ranges.keys.any { it in parameters }) updated["input_ranges"] = JsonObject(ranges.entries.associate { (k, v) -> remap(k) to v })
        }
        (config["static_inputs"] as? JsonArray)?.let { arr ->
            updated["static_inputs"] = JsonArray(arr.map { el ->
                val p = (el as? JsonPrimitive)?.contentOrNull
                if (p != null && p in parameters) JsonPrimitive(remap(p)) else el
            })
        }
        (config["force_inputs"] as? JsonArray)?.let { arr ->
            updated["force_inputs"] = JsonArray(arr.map { el ->
                val p = (el as? JsonPrimitive)?.contentOrNull
                if (p != null && p in parameters) JsonPrimitive(remap(p)) else el
            })
        }
        (config["output_names"] as? JsonObject)?.let { names ->
            if (names.keys.any { it in parameters }) updated["output_names"] = JsonObject(names.entries.associate { (k, v) -> remap(k) to v })
        }
        (config["outputs"] as? JsonObject)?.let { outs ->
            updated["outputs"] = JsonObject(outs.entries.associate { (k, v) ->
                val obj = v as? JsonObject
                val idVal = (obj?.get("id") as? JsonPrimitive)?.contentOrNull
                val nextVal = if (obj != null && idVal != null && idVal in parameters) JsonObject(obj + ("id" to JsonPrimitive(remap(idVal)))) else v
                remap(k) to nextVal
            })
        }
        (config["bake"] as? JsonObject)?.let { bakeObj ->
            runBestEffort("RigModifierStack.retargetParameters.bake") {
                val bake = io.github.psd2live.algorithms.simulation.SimBakeResult.fromJson(bakeObj)
                updated["bake"] = io.github.psd2live.core.RigIdConversion.forwardBake(bake, emptyMap(), parameters).toJson()
            }
        }
        return JsonObject(updated)
    }

    private fun retargetSimulation(config: JsonObject, source: String, back: String, glueKeys: Map<String, String>): JsonObject {
        // Keep the saved bake until the normal simulation preparation can refresh it against the new prefix.
        val updated = config.toMutableMap()
        val sourceId = JsonPrimitive(source)
        val backId = JsonPrimitive(back)
        (config["targets"] as? JsonArray)?.let { targets ->
            updated["targets"] = JsonArray(targets.map { if (it == sourceId) backId else it })
        }
        fun retargetObjects(field: String, key: String, from: JsonPrimitive, to: JsonPrimitive) {
            val objects = config[field] as? JsonArray ?: return
            updated[field] = JsonArray(objects.map { entry ->
                if (entry is JsonObject && entry[key] == from) JsonObject(entry + (key to to)) else entry
            })
        }
        retargetObjects("obstacles", "mesh", sourceId, backId)
        retargetObjects("walls", "mesh", sourceId, backId)
        retargetObjects(io.github.psd2live.core.sim.SimTextureDirections.FIELD, "mesh", sourceId, backId)
        retargetObjects(io.github.psd2live.core.sim.SimCollisionPaint.FIELD, "mesh", sourceId, backId)
        retargetObjects("automatic_weights", "target", JsonPrimitive("mesh:$source"), JsonPrimitive("mesh:$back"))
        (config["glue_roles"] as? JsonObject)?.let { roles ->
            updated["glue_roles"] = JsonObject(roles.mapKeys { (key, _) ->
                glueKeys[key] ?: key.split('|').let { parts ->
                    if (parts.size == 2 && (parts[0] == source || parts[1] == source)) {
                        val a = if (parts[0] == source) back else parts[0]
                        val b = if (parts[1] == source) back else parts[1]
                        if (a <= b) "$a|$b" else "$b|$a"
                    } else key
                }
            })
        }
        (config["bake"] as? JsonObject)?.let { bakeObj ->
            runBestEffort("RigModifierStack.retargetSimulation.bake") {
                val bake = io.github.psd2live.algorithms.simulation.SimBakeResult.fromJson(bakeObj)
                updated["bake"] = io.github.psd2live.core.RigIdConversion.forwardBake(bake, mapOf(source to back), emptyMap()).toJson()
            }
        }
        return JsonObject(updated)
    }

    /** Insert once for pre-skin documents. A removed or materialized node must stay removed. */
    fun withSkeleton(spec: io.github.psd2live.document.SkeletonSpec?): RigModifierStack {
        if (spec == null ||
            "skeleton-skin" in retiredIds || appliedCapabilities.any { it.type == SkeletonSkinModifier.TYPE }) return this
        val targets = spec.bones.flatMap { it.drawableIds }.distinct().map { ModifierTarget("mesh", it) }
        val existing = instances.firstOrNull { it.type == SkeletonSkinModifier.TYPE }
        if (existing != null) {
            if (targets.isEmpty() || existing.targets == targets || existing.id in appliedNodes) return this
            return copy(instances = instances.map { if (it.id == existing.id) it.copy(targets = targets) else it })
        }
        if (targets.isEmpty()) return this
        val id = if (instances.none { it.id == "skeleton-skin" }) "skeleton-skin" else null
        val appended = add(SkeletonSkinModifier.TYPE, 1, targets, id = id)
        val index = instances.indexOfFirst { it.type in setOf("geometry.bend", "simulation", "physics", "motion", "swing") ||
            it.type.startsWith("shadow.") }
        return if (index < 0) appended else appended.move(appended.instances.last().id, index)
    }

    fun index(id: String): Int = instances.indexOfFirst { it.id == id }.also { require(it >= 0) { "Unknown modifier: $id" } }

    fun toJson(): JsonObject = codec.encodeToJsonElement(serializer(), this) as JsonObject

    fun pluginReferences(): List<ModifierPluginReference> = instances.mapNotNull { it.plugin } + appliedCapabilities.mapNotNull { it.plugin }

    /** Frozen output carries its contract; only old capabilities without that contract need a package lookup. */
    fun runtimePluginReferences(): List<ModifierPluginReference> =
        instances.filterNot { it.id in appliedNodes }.mapNotNull { it.plugin } +
            appliedCapabilities.filter { it.provides == null }.mapNotNull { it.plugin }

    companion object {
        // Reject unknown state rather than silently discard ownership or a newer algorithm's configuration.
        private val codec = Json { encodeDefaults = true }
        init {
            io.github.psd2live.document.RigModifierHooks.validator = { fromJson(it) }
            io.github.psd2live.document.RigModifierHooks.skeletonSync = { json, spec ->
                val stack = fromJson(json)
                val next = stack.withSkeleton(spec)
                if (next === stack) json else next.toJson()
            }
        }
        fun decodePluginReference(value: JsonObject): ModifierPluginReference = codec.decodeFromJsonElement(value)
        fun fromJson(value: JsonObject): RigModifierStack = codec.decodeFromJsonElement(serializer(), value)

        /** Read only lock metadata when archiving a history whose snapshots are still lazy. */
        fun pluginReferences(value: JsonObject): List<ModifierPluginReference> = sequenceOf("instances", "appliedCapabilities")
            .flatMap { (value[it] as? JsonArray).orEmpty() }
            .mapNotNull { (it as? JsonObject)?.get("plugin") as? JsonObject }
            .map { codec.decodeFromJsonElement<ModifierPluginReference>(it) }
            .toList()
    }
}
