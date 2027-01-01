/** Builds the height-only fitted brow base grid from captured scaffold geometry. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The height-only fitted base. Angle, form, blink and spring belong to their own modifiers. */
class BrowFittedAlgorithm : ChangingModifierAlgorithmPlugin {
    /** Standalone entry point for neutral scaffold input. Authored residuals use [project] and BindingMerge. */
    override fun changes(input: RigIR, instance: RigModifierInstance, context: ModifierAlgorithmContext, checkpoint: () -> Unit): ModifierModelChanges {
        val inputs = BrowFittedInputs.decode(context)
        require(context.upstream.any { it.type == "rig.scaffold" && it.instanceId == inputs.scaffold && it.targets.containsAll(instance.targets) }) {
            "Fitted brow requires its captured scaffold provider"
        }
        for (eye in inputs.eyes.values) require(context.upstream.any {
            (it.capability == "eye/fitted" || it.type == "eye/fitted" || it.type == "eye") && it.instanceId == eye.provider
        }) {
            "Fitted brow requires its captured eye measurements provider"
        }
        val targets = instance.targets.mapTo(hashSetOf()) { it.id }
        val source = input.copy(meshes = input.meshes.filter { it.id in targets })
        require(source.meshes.filter { it.id in inputs.layers }.all { mesh ->
            mesh.offsets?.axes.isNullOrEmpty() && mesh.shapes.isEmpty()
        }) { "Fitted brow requires a neutral scaffold before authored motion is merged" }
        val desired = project(source, instance, inputs, context.resources.getValue(BrowFittedInputs.VERTICES), checkpoint, input.authoring.landmarks)
        val declared = desired.parameters
        val existing = input.parameters.associateBy { it.id }
        val added = declared.filter { it.id !in existing }
        for (parameter in declared) require(existing[parameter.id]?.let { it.copy(name = parameter.name) == parameter } != false) {
            "Incompatible fitted brow parameter ${parameter.id}"
        }
        val original = input.meshes.associateBy { it.id }
        val before = source.meshes.associateBy { it.id }
        val updated = desired.meshes.mapNotNull { mesh ->
            if (mesh === before[mesh.id]) null else {
                val old = original.getValue(mesh.id)
                val next = old.copy(geometry = mesh.geometry, offsets = mesh.offsets)
                ModifierObjectUpdate(old, next).takeIf { old != next }
            }
        }
        val groupId = ModifierParameterGroups.resolveId(instance, ModifierParameterGroups.BROWS)
        val tree = ModifierParameterGroups.appendToFolder(
            input.parameterTree, input.parameters.map { it.id }, added.map { it.id }, groupId, inputs.groupName,
        ).takeIf { it != input.parameterTree }?.let { ModifierFieldChange(input.parameterTree, it) }
        return ModifierModelChanges(parameters = ModifierObjectChanges(added = added),
            meshes = ModifierObjectChanges(updated = updated), parameterTree = tree)
    }

    /** Produces the canonical local transition for the host's authored residual merge. */
    fun project(
        source: RigIR,
        instance: RigModifierInstance,
        inputs: BrowFittedInputs,
        vertices: ModifierAlgorithmResource,
        checkpoint: () -> Unit = {},
        landmarks: MetaRigLandmarks? = source.authoring.landmarks,
    ): RigIR {
        require(instance.version >= 1 && instance.targets.all { it.kind == "mesh" }) { "Unsupported fitted brow instance" }
        require(instance.config["scaffold"]?.jsonPrimitive?.content == inputs.scaffold) { "Mismatched fitted brow scaffold" }
        val lift = (instance.config["values"]?.jsonObject?.get("lift")?.jsonPrimitive?.float ?: 45f) / 100f
        require(lift in 0.2f..1f) { "Invalid fitted brow lift" }
        val raw = ScaffoldMeshContext.decodeRawMeshes(vertices, checkpoint)
        val targets = instance.targets.mapTo(hashSetOf()) { it.id }
        require(source.meshes.mapTo(hashSetOf()) { it.id }.containsAll(targets))
        val left = "ParamBrowLY"
        val right = "ParamBrowRY"
        val parameters = listOf(Parameter(left, inputs.leftName, -1f, 1f, 0f), Parameter(right, inputs.rightName, -1f, 1f, 0f))
        val meshes = source.meshes.map { mesh ->
            checkpoint()
            if (mesh.id !in targets) return@map mesh
            val layer = inputs.layers[mesh.id] ?: return@map mesh
            mesh.geometry ?: return@map mesh
            val captured = raw.getValue(layer.canonical)
            val positions = captured.rigPositions
            val frame = layer.frame
            val normalized = FloatArray(positions.size) { index ->
                val coordinate = positions[index]
                if (mesh.parent == null) coordinate
                else if (index % 2 == 0) (coordinate - frame.left) / frame.width.coerceAtLeast(1e-4f)
                else (coordinate - frame.top) / frame.height.coerceAtLeast(1e-4f)
            }
            val nextMesh = MeshGeometry(Floats.wrap(normalized), Floats.wrap(captured.atlasUvs), Ints.wrap(captured.triangles))
            val y = if (layer.side == Side.LEFT) left else right
            val brow = inputs.fits[layer.side]?.takeIf { layer.primary }?.let { capturedFit ->
                val resolvedFit = BindingLandmarks.resolveBrowFit(capturedFit, mesh.id, positions, landmarks)
                val capturedEye = inputs.eyes[layer.side]?.let { BrowShapeInputs.Eye(it.opening, it.width) }
                val travel = BindingLandmarks.resolveBrowTravel(resolvedFit, capturedEye, lift, landmarks)
                BrowRig(resolvedFit, travel, BrowOptions(), checkpoint)
            }
            val grid = brow?.grid(positions, frame, y, if (layer.side == Side.LEFT) "ParamBrowLAngle" else "ParamBrowRAngle")
                ?: fallback(positions.size, layer, y, inputs.fallbackLift)
            mesh.copy(geometry = nextMesh, offsets = grid)
        }
        val group = ParameterNode.Group("ParamGroupBrows", inputs.groupName, true,
            parameters.map { ParameterNode.Param(it.id) })
        return source.copy(meshes = meshes, parameters = parameters, parameterTree = listOf(group))
    }

    private fun fallback(size: Int, layer: BrowFittedInputs.Layer, parameter: String, lift: Float): KeyGrid<MeshOffsets> {
        val keys = Floats.values(-1f, 0f, 1f)
        return KeyGrid(listOf(KeyAxis(parameter, keys)), (0 until keys.size).map { index ->
            val dy = -keys[index] * layer.height * lift / 100f / layer.frame.height
            KeyCell(Ints.values(index), meshOffsets(FloatArray(size) { if (it % 2 == 0) 0f else dy }))
        })
    }
}
