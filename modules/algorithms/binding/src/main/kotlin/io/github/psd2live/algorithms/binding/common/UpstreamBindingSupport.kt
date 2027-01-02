/** Shared upstream provider validation, part composition, and parameter-tree helpers for binding plugins. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.algorithms.physics.PhysicsGroups
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierFieldChange
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.ModifierParameterGroups
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.ModifierUpstreamCapability
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.ParameterNode
import io.github.psd2live.format.model.PhysicsGroup
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.core.modifier.ModifierSourceLayer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal fun ModifierUpstreamCapability.toInstance(id: String = requireNotNull(instanceId)): RigModifierInstance =
    RigModifierInstance(id, type, version, targets, config = config, outputAliases = outputAliases, plugin = plugin)

internal fun ModifierEvaluationInput.requireProvider(
    capability: String,
    id: String,
    targets: Collection<ModifierTarget> = emptyList(),
    predicate: (ModifierUpstreamCapability) -> Boolean = { true },
    lazyMessage: () -> String,
): ModifierUpstreamCapability = requireNotNull(
    providers(capability).singleOrNull {
        it.instanceId == id && (targets.isEmpty() || it.targets.containsAll(targets)) && predicate(it)
    },
    lazyMessage,
)

internal fun ModifierEvaluationInput.requireScaffoldV2(
    scaffoldId: String,
    targets: Collection<ModifierTarget>,
    lazyMessage: () -> String,
): ModifierUpstreamCapability = requireProvider("rig.scaffold", scaffoldId, targets, { it.version == 2 }, lazyMessage)

internal fun ModifierEvaluationInput.hasCompatibleProvider(
    capability: String,
    id: String,
    targets: Collection<ModifierTarget>,
    versions: IntRange? = null,
    scaffold: JsonElement? = null,
    base: JsonElement? = null,
): Boolean = providers(capability).any {
    it.instanceId == id && (versions == null || it.version in versions) && it.targets.containsAll(targets) &&
        (scaffold == null || it.config["scaffold"] == scaffold) && (base == null || it.config["base"] == base)
}

internal fun ModifierEvaluationInput.requireCompatibleProvider(
    capability: String,
    id: String,
    targets: Collection<ModifierTarget>,
    versions: IntRange? = null,
    scaffold: JsonElement? = null,
    base: JsonElement? = null,
    lazyMessage: () -> String,
): ModifierUpstreamCapability = requireProvider(
    capability, id, targets,
    {
        (versions == null || it.version in versions) &&
            (scaffold == null || it.config["scaffold"] == scaffold) &&
            (base == null || it.config["base"] == base)
    },
    lazyMessage,
)

internal fun partBaseConfig(instance: RigModifierInstance, vararg optionalKeys: String): JsonObject = buildJsonObject {
    put("scaffold", instance.config.getValue("scaffold").jsonPrimitive.content)
    for (key in optionalKeys) instance.config[key]?.let { put(key, it) }
}

internal fun partBaseInstance(
    instance: RigModifierInstance, baseType: String, baseVersion: Int, baseConfig: JsonObject,
): RigModifierInstance = RigModifierInstance(
    id = instance.id, type = baseType, version = baseVersion, targets = instance.targets,
    config = baseConfig, outputAliases = instance.outputAliases, plugin = instance.plugin,
)

internal fun partUpstreamCapability(
    instance: RigModifierInstance,
    capability: String = instance.type,
    type: String = instance.type,
    version: Int = instance.version,
    config: JsonObject = instance.config,
): ModifierUpstreamCapability =
    ModifierUpstreamCapability(capability, type, version, instance.targets, instance.id, config)

internal fun partBaseContext(
    context: ModifierAlgorithmContext, upstream: List<ModifierUpstreamCapability>, filterSubPrefix: Boolean = true,
): ModifierAlgorithmContext {
    val baseValues = context.values["base_context"]?.jsonObject ?: context.values
    val resources = if (filterSubPrefix) context.resources.filterKeys { !it.startsWith("sub:") } else context.resources
    return ModifierAlgorithmContext(baseValues, resources, upstream)
}

internal fun partSubContext(
    instance: RigModifierInstance,
    context: ModifierAlgorithmContext,
    subContexts: Map<String, JsonElement>?,
    subType: String,
    upstream: List<ModifierUpstreamCapability>,
    filterSubPrefix: Boolean = true,
): ModifierAlgorithmContext {
    val subValues = requireNotNull(subContexts?.get(subType)?.jsonObject) {
        "${instance.id}: missing enabled sub-context $subType"
    }
    val prefix = "sub:$subType:"
    val subResources = if (filterSubPrefix) {
        context.resources.filterKeys { it.startsWith(prefix) }.mapKeys { it.key.removePrefix(prefix) }
    } else {
        context.resources.entries.associate { (k, v) -> (if (k.startsWith(prefix)) k.removePrefix(prefix) else k) to v }
    }
    return ModifierAlgorithmContext(subValues, subResources, upstream)
}

internal fun JsonObject.valuePercent(
    key: String, default: Float, range: ClosedFloatingPointRange<Float>, lazyMessage: (Float) -> String,
): Float = ((this["values"]?.jsonObject?.get(key)?.jsonPrimitive?.float ?: default).also {
    require(it in range) { lazyMessage(it) }
}) / 100f

internal fun requireCompatibleParameterAdditions(
    input: ModifierEvaluationInput, declared: List<Parameter>, lazyMessage: (Parameter) -> String,
): List<Parameter> = declared.filter { parameter ->
    val existing = input.parameter(parameter.id)
    require(existing == null || existing.copy(name = parameter.name) == parameter) { lazyMessage(parameter) }
    existing == null
}

internal fun requireCompatibleParameters(
    input: ModifierEvaluationInput, declared: List<Parameter>, lazyMessage: (Parameter) -> String,
): Pair<List<Parameter>, List<Parameter>> {
    val reused = declared.mapNotNull { parameter ->
        input.parameter(parameter.id)?.also {
            require(it.copy(name = parameter.name) == parameter) { lazyMessage(parameter) }
        }
    }
    val reusedIds = reused.mapTo(hashSetOf()) { it.id }
    return declared.filterNot { it.id in reusedIds } to reused
}

internal fun appendParameterFolderChange(
    input: ModifierEvaluationInput,
    instance: RigModifierInstance,
    addedIds: List<String>,
    defaultFolderId: String,
    folderName: String,
): ModifierFieldChange<List<ParameterNode>>? {
    val tree = input.parameterTree
    val folderId = ModifierParameterGroups.resolveId(instance, defaultFolderId)
    val next = ModifierParameterGroups.appendToFolder(tree, input.parameters.map { it.id }, addedIds, folderId, folderName)
    return next.takeIf { it != tree }?.let { ModifierFieldChange(tree, it) }
}

internal fun appendParameterTreeGroupChange(
    input: ModifierEvaluationInput,
    instance: RigModifierInstance,
    defaultFolderId: String,
    folderName: String,
    memberIds: List<String>,
    addedIds: Set<String>,
): ModifierFieldChange<List<ParameterNode>>? {
    val tree = input.parameterTree
    val folder = ParameterNode.Group(
        ModifierParameterGroups.resolveId(instance, defaultFolderId),
        folderName, true, memberIds.map { ParameterNode.Param(it) },
    )
    val updated = BindingMerge.appendTree(
        RigIR(input.canvas, input.parameters, parameterTree = tree),
        listOf(folder), addedIds, instance.outputAliases.keys.any { it.startsWith("parameter-folder:") },
    )
    return updated.takeIf { it != tree }?.let { ModifierFieldChange(tree, it) }
}

internal fun mergePhysicsEditSlots(
    input: ModifierEvaluationInput,
    instance: RigModifierInstance,
    rules: List<RigPhysicsEdit>,
    available: Set<String>,
    unknownSlotMessage: () -> String,
    invalidSlotMessage: (RigPhysicsEdit) -> String,
    conflictSlotMessage: (RigPhysicsEdit, PhysicsGroup) -> String,
): ModifierObjectChanges<PhysicsGroup> {
    if (instance.config["physicsEnabled"]?.jsonPrimitive?.boolean == false) return ModifierObjectChanges()
    val overrides = instance.config["physics"]?.jsonObject.orEmpty()
    require(overrides.keys.all { slot -> rules.any { it.id == slot } }, unknownSlotMessage)
    if (rules.isEmpty()) return ModifierObjectChanges()
    val existing = input.physics.groups
    val additions = mutableListOf<PhysicsGroup>()
    val reused = mutableListOf<PhysicsGroup>()
    for (rule in rules) {
        val edit = overrides[rule.id]?.jsonObject?.let(RigPhysicsEdit::fromJson) ?: rule
        require(
            edit.inputs.isNotEmpty() && edit.outputs.isNotEmpty() && edit.parameters.all { it in available } &&
                edit.inputs.none { it.parameter in edit.outputParameters },
        ) { invalidSlotMessage(rule) }
        val group = PhysicsGroups.fromSetting(edit.copy(id = instance.outputId("physics:${rule.id}")))
        val compatible = (existing + additions).firstOrNull { it.copy(id = group.id, name = group.name) == group }
        if (compatible != null) {
            if (compatible in existing && compatible !in reused) reused += compatible
            continue
        }
        val outputs = group.outputs.mapTo(hashSetOf()) { it.parameter }
        require((existing + additions).none { it.id == group.id || it.outputs.any { output -> output.parameter in outputs } }) {
            conflictSlotMessage(rule, group)
        }
        additions += group
    }
    return ModifierObjectChanges(added = additions, reused = reused)
}

internal data class EyeModifierScope(
    val targets: Set<ModifierTarget>,
    val fitted: ModifierUpstreamCapability,
    val preceding: List<ModifierUpstreamCapability>,
)

internal fun resolveEyeModifierScope(
    input: ModifierEvaluationInput,
    instance: RigModifierInstance,
    sourceTargets: Set<String>,
    type: String,
    label: String,
    duplicateMessage: String,
): EyeModifierScope {
    val scaffold = instance.config.getValue("scaffold")
    val targets = instance.targets.toSet()
    require(sourceTargets.all { ModifierTarget("mesh", it) in targets })
    input.requireScaffoldV2(scaffold.jsonPrimitive.content, targets) { "$label requires a version 2 source scaffold" }
    val fitted = input.requireProvider("eye/fitted", instance.config.getValue("base").jsonPrimitive.content, targets) {
        "Missing fitted eye provider"
    }
    require(fitted.version in 1..4) { "$label requires fitted eyes v1..v4" }
    val preceding = input.upstream.filter { it.config["scaffold"] == scaffold && it.targets.any(targets::contains) }
    require(preceding.none { it.capability == type }) { duplicateMessage }
    return EyeModifierScope(targets, fitted, preceding)
}

internal fun eyeMotionFactory(
    values: Map<String, JsonElement>,
    fits: Map<Side, EyeFit>,
    artwork: Map<Side, EyeArtwork>,
): (EyeOptions) -> FittedEyeMotion {
    val motions = HashMap<EyeOptions, FittedEyeMotion>()
    return { options ->
        motions.getOrPut(options) {
            FittedEyeMotion(fits.mapValues { (side, fit) ->
                EyeRig(
                    fit.copy(artwork = artwork[side]),
                    EyeModifierSupport.knob(values, "lowerShare", 5f, 0f..50f),
                    EyeModifierSupport.knob(values, "roundness", 100f, 40f..160f),
                    EyeModifierSupport.knob(values, "lashSquash", 60f, 20f..100f),
                    options.smileArc, options.smilePush, options.wideLift,
                )
            }, options)
        }
    }
}

internal fun requireEyeLidGridUnchanged(
    mesh: Mesh,
    side: Side,
    lid: EyeRig.EyeMesh,
    layerId: String,
    rigPositions: FloatArray,
    frame: Bounds,
    motion: FittedEyeMotion,
    message: String,
) {
    val expected = if (side == Side.NONE) EyeModules.pairedLidGrid(lid, layerId, rigPositions, frame, motion)
    else EyeModules.lidGrid(lid, side, rigPositions, frame, motion.rigs.getValue(side), motion.options, layerId)
    require(mesh.offsets == expected || (expected != null &&
        expected.axes.all { axis -> mesh.offsets?.axes?.any { it.parameter == axis.parameter } == true })) { message }
}

internal data class EyeLidTarget(
    val material: EyeSmileInputs.Target,
    val layer: ModifierSourceLayer,
    val lid: EyeRig.EyeMesh,
    val frame: Bounds,
    val side: Side,
    val mesh: Mesh,
    val branch: List<Deformer>,
    val loweredCarrier: Boolean,
    val rigPositions: FloatArray,
)

internal fun resolveEyeLidTarget(
    input: ModifierEvaluationInput,
    captured: EyeSmileInputs.Companion.Decoded,
    target: ModifierTarget,
    label: String,
    checkpoint: () -> Unit,
): EyeLidTarget? {
    val material = captured.measurements.targets[target.id] ?: return null
    val layer = captured.art.layerForTarget(target.id)
    val lid = EyeModules.meshOf(layer.tag, layer.role) ?: return null
    val frame = material.frame.let { Bounds(it.left, it.top, it.right, it.bottom) }
    val side = Side.valueOf(layer.side)
    val mesh = requireNotNull(input.mesh(target.id)) { "Missing fitted lid: ${target.id}" }
    val branch = input.parentsOfMesh(target.id)
    val loweredCarrier = mesh.parent != material.parent
    require(!loweredCarrier || (mesh.parent != null && (material.parent == null || branch.any { it.id == material.parent }))) {
        "$label cannot migrate a fitted lid carrier: ${target.id}"
    }
    val rigPositions = IncomingRigMesh.rigPositionsThroughCarrier(input, mesh, frame, material.parent, branch, checkpoint)
    return EyeLidTarget(material, layer, lid, frame, side, mesh, branch, loweredCarrier, rigPositions)
}

internal fun applyPrecedingEyeOptions(
    base: EyeOptions,
    preceding: List<ModifierUpstreamCapability>,
    target: ModifierTarget,
): EyeOptions {
    val wide = preceding.lastOrNull { it.capability == "eye.wide" && target in it.targets }
    val smile = preceding.lastOrNull { it.capability == "eye.smile" && target in it.targets }
    val wideValues = wide?.config?.get("values")?.jsonObject.orEmpty()
    val smileValues = smile?.config?.get("values")?.jsonObject.orEmpty()
    return base.copy(
        wide = wide != null,
        wideLift = EyeModifierSupport.knob(wideValues, "lift", 10f, 0f..80f),
        smile = smile != null,
        smileArc = .12f * EyeModifierSupport.knob(smileValues, "arch", 100f, 0f..200f),
        smilePush = EyeModifierSupport.knob(smileValues, "push", 50f, 0f..100f),
    )
}

internal data class MouthSourceGeometry(
    val points: FloatArray,
    val positions: FloatArray,
    val directParent: Boolean,
    val matchesSource: Boolean,
)

internal fun resolveMouthSourceGeometry(
    input: ModifierEvaluationInput,
    mesh: Mesh,
    geometry: MeshGeometry,
    material: ScaffoldMesh.RawMesh,
    frame: Bounds,
    canonicalParent: String?,
    parent: String?,
    checkpoint: () -> Unit,
): MouthSourceGeometry {
    val rawPositions = mouthLayerPositions(material.rigPositions, frame, canonicalParent, checkpoint)
    val directParent = BindingWrap.isDirectParent(mesh.parent, parent)
    val matchesSource = directParent &&
        geometry == MeshGeometry(Floats.wrap(rawPositions), Floats.wrap(material.atlasUvs), Ints.wrap(material.triangles))
    val points = when {
        matchesSource -> material.rigPositions
        directParent && geometry.uvs == Floats.wrap(material.atlasUvs) ->
            mouthRigPointsFromLocal(geometry.positions, frame, canonicalParent != null, checkpoint)
        BindingWrap.hasAncestor(input, mesh.parent, parent) && geometry.uvs == Floats.wrap(material.atlasUvs) ->
            IncomingRigMesh.rigPositionsThroughCarrier(input, mesh, frame, parent, checkpoint = checkpoint)
        else -> mouthSourcePoints(material, geometry, checkpoint)
    }
    val positions = if (matchesSource) rawPositions else mouthLayerPositions(points, frame, canonicalParent, checkpoint)
    return MouthSourceGeometry(points, positions, directParent, matchesSource)
}
