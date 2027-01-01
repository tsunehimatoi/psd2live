/** Binds brow angle sweep, horizontal shift, and arch shapes onto fitted brows. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Binds the angle sweep, sideways motion and arch to the fitted brow's source vertices. */
class BrowShapeAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" })
        val source = BrowShapeInputs.decode(input.context, checkpoint)
        val scaffold = instance.config.getValue("scaffold").jsonPrimitive.content
        val base = instance.config.getValue("base").jsonPrimitive.content
        require(input.providers("rig.scaffold").any {
            it.instanceId == scaffold && it.version == 2 && it.targets.containsAll(instance.targets)
        }) { "Brow shape v2 requires a shared v2 scaffold" }
        val fitted = requireNotNull(input.providers("brow/fitted").singleOrNull {
            it.instanceId == base && it.version in 1..2 && it.targets.containsAll(instance.targets) &&
                it.config["scaffold"] == instance.config["scaffold"]
        }) { "Brow shape v2 requires a compatible fitted brow provider" }
        require(source.targets.keys.all { ModifierTarget("mesh", it) in instance.targets })
        if (source.eyeProvider != null) require(input.providers("eye/fitted").any {
            it.instanceId == source.eyeProvider && it.version >= 1 && it.config["scaffold"] == instance.config["scaffold"]
        }) { "Brow shape v2 requires its captured fitted eyes" }
        if (source.names.isEmpty()) return ModifierModelChanges()

        val lift = value(fitted.config, "lift", 45f, .2f..1f)
        val strength = value(instance.config, "strength", 100f, 0f..2f)
        val additions = parameters(source)
        val existing = additions.mapNotNull { parameter ->
            input.parameter(parameter.id)?.also {
                require(it.copy(name = parameter.name) == parameter) { "Incompatible brow shape parameter ${parameter.id}" }
            }
        }
        val added = additions.filter { next -> existing.none { it.id == next.id } }
        val updated = source.targets.mapNotNull { (id, target) ->
            checkpoint()
            val before = requireNotNull(input.mesh(id))
            val next = bind(input, before, target, lift, strength, added, checkpoint)
            ModifierObjectUpdate(before, next).takeIf { before != next }
        }
        val tree = if (added.isEmpty()) null else {
            val id = ModifierParameterGroups.resolveId(instance, ModifierParameterGroups.BROWS)
            ModifierParameterGroups.appendToFolder(
                input.parameterTree, input.parameters.map { it.id }, added.map { it.id }, id, source.groupName,
            ).takeIf { it != input.parameterTree }?.let { ModifierFieldChange(input.parameterTree, it) }
        }
        return ModifierModelChanges(parameters = ModifierObjectChanges(added = added, reused = existing),
            meshes = ModifierObjectChanges(updated = updated), parameterTree = tree)
    }

    private fun bind(
        input: ModifierEvaluationInput, mesh: Mesh, target: BrowShapeInputs.Target, lift: Float, strength: Float,
        addedParameters: List<Parameter>,
        checkpoint: () -> Unit,
    ): Mesh {
        val side = if (target.fit.side == Side.LEFT) "L" else "R"
        val height = "ParamBrow${side}Y"
        val angle = "ParamBrow${side}Angle"
        require(input.parameter(height)?.let { it.min == -1f && it.max == 1f && it.default == 0f && !it.blend } == true)
        val geometry = requireNotNull(mesh.geometry)
        require(BindingWrap.hasAncestor(input, mesh.parent, target.parent) &&
            geometry.positions.size >= 2 && geometry.positions.size % 2 == 0) {
            "Brow shape v2 requires the fitted source mesh and parent frame"
        }
        val rigPositions = IncomingRigMesh.rigPositionsThroughCarrier(input, mesh, target.frame, target.parent, checkpoint = checkpoint)
        val landmarks = BindingLandmarks.of(input)
        val fit = BindingLandmarks.resolveBrowFit(target.fit, mesh.id, target.raw.rigPositions, landmarks)

        val travel = BindingLandmarks.resolveBrowTravel(fit, target.eye, lift, landmarks)
        val expectedOffsets = BrowRig(fit, travel, BrowOptions(), checkpoint).grid(rigPositions, target.frame, height, angle)
        val extraAxes = mesh.offsets != expectedOffsets &&
            expectedOffsets.axes.all { axis -> mesh.offsets?.axes?.any { it.parameter == axis.parameter } == true }
        val headAxes = setOf("ParamAngleX", "ParamAngleY", "ParamAngleZ")
        require((mesh.offsets == expectedOffsets || extraAxes) && mesh.shapes.all { it.parameter in headAxes } && mesh.channels.isEmpty()) {
            "Brow shape v2 requires the unedited fitted height grid, without earlier mesh motion or drawing tracks"
        }
        val rig = BrowRig(fit, travel, BrowOptions(shape = true, shapeStrength = strength), checkpoint)
        val afterOffsets = rig.grid(rigPositions, target.frame, height, angle)
        val mergedOffsets = if (!extraAxes) afterOffsets else {
            // Residual composition samples only declared live parameters. The angle is new
            // in this change, so resolving solely against input silently drops its motion.
            val parameters = input.parameters + addedParameters
            val branch = input.parentsOfMesh(mesh.id)
            val current = RigIR(input.canvas, parameters, deformers = branch, meshes = listOf(mesh))
            val canonical = mesh.copy(offsets = null, shapes = emptyList(), channels = emptyMap())
            val stationary = BindingProjection.retain(RigIR(input.canvas, input.parameters,
                deformers = branch, meshes = listOf(canonical)), emptySet(), checkpoint = checkpoint)
            fun projection(offsets: KeyGrid<MeshOffsets>) = stationary.copy(parameters = current.parameters,
                meshes = listOf(canonical.copy(offsets = offsets)))
            val vertices = List(geometry.positions.size / 2) { VertexSource.FromOld(it) }
            GeometryResidual.geometry(current, projection(expectedOffsets), projection(afterOffsets), mesh.id, vertices, vertices, checkpoint)
        }
        val shapes = rig.shapes(rigPositions, target.frame, "ParamBrow${side}X",
            "ParamBrow${side}Form", EyeModules.open(target.fit.side), wide = false).map { shape ->
            shape.copy(shapes = shape.shapes.map { form ->
                form?.let { MeshShape(it.deltas, mesh.drawOrder, mesh.opacity, mesh.multiply, mesh.screen) }
            })
        }
        return mesh.copy(offsets = mergedOffsets, shapes = mesh.shapes + shapes)
    }

    private fun value(config: JsonObject, key: String, default: Float, range: ClosedFloatingPointRange<Float>): Float =
        ((config["values"]?.jsonObject?.get(key)?.jsonPrimitive?.float ?: default) / 100f).also {
            require(it in range) { "Invalid brow shape $key" }
        }

    companion object {
        const val TYPE = "brow.shape"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.62726f772e7368617065.v2/shape"

        fun parameters(source: BrowShapeInputs): List<Parameter> {
            val sides = source.targets.values.mapTo(hashSetOf()) { it.fit.side }
            val suffixes = listOf("X", "Angle", "Form")
            return source.names.mapIndexed { index, name ->
                val left = index % 2 == 0
                val suffix = suffixes[index / 2]
                val blend = suffix != "Angle" && (if (left) Side.LEFT else Side.RIGHT) in sides
                Parameter("ParamBrow${if (left) "L" else "R"}$suffix", name, -1f, 1f, 0f, blend = blend,
                    keys = if (blend) Floats.values(-1f, 0f, 1f) else null)
            }
        }
    }
}
