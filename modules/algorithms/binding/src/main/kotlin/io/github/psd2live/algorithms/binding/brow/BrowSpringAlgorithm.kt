/** Adds overshoot spring shapes and physics pendulums to fitted brow meshes. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.ModifierObjectUpdate
import io.github.psd2live.core.modifier.ModifierParameterGroups
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.ReadingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive

/** Adds the fitted brow's own overshoot shapes and pendulums to the live binding. */
class BrowSpringAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" })
        val source = BrowSpringInputs.decode(input.context, checkpoint)
        require(source.targets.keys.all { ModifierTarget("mesh", it) in instance.targets })
        val scaffold = instance.config.getValue("scaffold")
        val base = instance.config.getValue("base").jsonPrimitive.content
        input.requireScaffoldV2(scaffold.jsonPrimitive.content, instance.targets) {
            "Brow spring v2 requires a shared v2 scaffold"
        }
        val fitted = input.requireCompatibleProvider("brow/fitted", base, instance.targets, versions = 1..2, scaffold = scaffold) {
            "Brow spring v2 requires a compatible fitted brow provider"
        }
        if (source.eyeProvider != null) require(input.providers("eye/fitted").any {
            it.instanceId == source.eyeProvider && it.version >= 1 && it.config["scaffold"] == scaffold
        }) { "Brow spring v2 requires its captured fitted eyes" }
        val shape = source.shapeProvider?.let { provider ->
            requireNotNull((input.providers(SHAPE) + input.providers(SHAPE_ENTRYPOINT)).singleOrNull {
                it.instanceId == provider && it.version in 1..2 && it.config["scaffold"] == scaffold &&
                    it.config["base"] == JsonPrimitive(base) && it.targets.containsAll(instance.targets)
            }) { "Brow spring v2 requires its captured brow shape" }
        }
        val (added, reused) = requireCompatibleParameters(input, parameters(source)) {
            "Incompatible brow spring parameter ${it.id}"
        }
        val lift = value(fitted.config, "lift", 45f, 20f..100f)
        val strength = shape?.let { value(it.config, "strength", 100f, 0f..200f) } ?: 1f
        val options = BrowOptions(shape = shape != null, shapeStrength = strength, spring = true)
        val updates = source.targets.map { (id, target) ->
            checkpoint()
            val mesh = requireNotNull(input.mesh(id))
            ModifierObjectUpdate(mesh, bind(input, mesh, target, lift, options, checkpoint))
        }
        val tree = if (added.isEmpty()) null else appendParameterFolderChange(
            input, instance, added.map { it.id }, ModifierParameterGroups.PHYSICS, source.group,
        )
        val physics = if (instance.config["physicsEnabled"]?.jsonPrimitive?.boolean == false) ModifierObjectChanges()
        else BrowSpringPhysics.changes(input.physics, instance, (input.parameters + added).mapTo(hashSetOf()) { it.id }, source.physicsNames)
        return ModifierModelChanges(parameters = ModifierObjectChanges(added = added, reused = reused),
            meshes = ModifierObjectChanges(updated = updates), parameterTree = tree, physicsGroups = physics)
    }

    private fun bind(
        input: ModifierEvaluationInput, mesh: Mesh, target: BrowSpringInputs.Target, lift: Float,
        options: BrowOptions, checkpoint: () -> Unit,
    ): Mesh {
        val side = suffix(target.fit.side)
        val height = "ParamBrow${side}Y"
        val angle = "ParamBrow${side}Angle"
        require(input.parameter(height)?.let { it.min == -1f && it.max == 1f && it.default == 0f && !it.blend } == true)
        if (options.shape) require(input.parameter(angle)?.let { it.min == -1f && it.max == 1f && it.default == 0f && !it.blend } == true)
        val frame = target.frame
        val geometry = requireNotNull(mesh.geometry)
        require(geometry.positions.size >= 2 && geometry.positions.size % 2 == 0) {
            "Brow spring requires valid vertex positions: ${mesh.id}"
        }
        val landmarks = BindingLandmarks.of(input)
        val fit = BindingLandmarks.resolveBrowFit(target.fit, mesh.id, target.raw.rigPositions, landmarks)
        val capturedEye = target.eye?.let { BrowShapeInputs.Eye(it.opening, it.width) }
        val travel = BindingLandmarks.resolveBrowTravel(fit, capturedEye, lift, landmarks)
        val rig = BrowRig(fit, travel, options, checkpoint)
        val spring = "ParamBrow${side}Spring"
        require(mesh.shapes.none { it.parameter == spring } && mesh.offsets?.axes.orEmpty().none { it.parameter == spring }) {
            "Brow spring already has a track: ${mesh.id}"
        }
        val branch = input.parentsOfMesh(mesh.id)
        val current = RigIR(input.canvas, input.parameters, meshes = listOf(mesh), deformers = branch)
        val defaults = current.parameters.associate { it.id to it.default }
        val rest = { id: String -> defaults[id] ?: 0f }
        val order = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, rest)
        val opacity = mesh.channels.scalarAt(Channel.OPACITY, mesh.opacity, rest)
        val multiply = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, rest)
        val screen = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, rest)
        // Lowered blink grids may introduce a carrier and renormalize the mesh. Locate the
        // captured source parent still in that chain; authored ancestors remain on the live mesh.
        val sourceParent = target.branch.firstOrNull()?.let { fingerprint ->
            branch.firstOrNull { BrowSpringInputs.fingerprint(it) == fingerprint }?.id
        }
        val rigPositions = IncomingRigMesh.rigPositionsThroughCarrier(
            input, mesh, frame, sourceParent, branch, checkpoint,
        )
        val shape = rig.shapes(rigPositions, frame, "ParamBrow${side}X", "ParamBrow${side}Form",
            EyeModules.open(target.fit.side), wide = false, spring = spring).single { it.parameter == spring }
        val normalizedPositions = FloatArray(rigPositions.size) { index ->
            if (index % 1024 == 0) checkpoint()
            val coordinate = rigPositions[index]
            if (sourceParent == null) coordinate
            else if (index % 2 == 0) (coordinate - frame.left) / frame.width.coerceAtLeast(1e-4f)
            else (coordinate - frame.top) / frame.height.coerceAtLeast(1e-4f)
        }
        val sourceMesh = mesh.copy(parent = sourceParent, geometry = geometry.copy(positions = Floats.wrap(normalizedPositions)),
            offsets = null, shapes = emptyList())
        val previous = RigIR(input.canvas, input.parameters, meshes = listOf(sourceMesh), deformers = branch)
        val generated = shape.copy(shapes = shape.shapes.map { form -> form?.let {
            val delta = if (sourceParent != null || target.branch.isEmpty()) it.deltas else
                Floats.wrap(FloatArray(it.deltas.size) { i -> it.deltas[i] * if (i % 2 == 0) frame.width else frame.height })
            MeshShape(delta, order, opacity, multiply, screen)
        } })
        val desired = previous.copy(meshes = listOf(sourceMesh.copy(shapes = listOf(generated))))
        val correspondence = (0 until rigPositions.size / 2).map { VertexSource.FromOld(it) }
        val contribution = current.copy(meshes = listOf(mesh.copy(shapes = emptyList())))
        val merged = MeshBlendResidual.merge(contribution, contribution, previous, desired, mesh.id,
            correspondence, correspondence, checkpoint)
        return mesh.copy(shapes = merged + mesh.shapes)
    }

    private fun value(config: JsonObject, key: String, default: Float, range: ClosedFloatingPointRange<Float>): Float =
        config.valuePercent(key, default, range) { "Invalid fitted brow $key" }

    companion object {
        const val TYPE = "brow.spring"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.62726f772e737072696e67.v2/spring"
        const val SHAPE = "brow.shape"
        const val SHAPE_ENTRYPOINT = "builtin.62726f772e7368617065.v2/shape"
        val optionalUpstream = setOf("eye/fitted", SHAPE, SHAPE_ENTRYPOINT)
        val writes = setOf("mesh", "parameter", "hierarchy", "physics")

        fun parameters(source: BrowSpringInputs): List<Parameter> {
            val sides = source.targets.values.mapTo(hashSetOf()) { it.fit.side }
            return listOf(Side.LEFT, Side.RIGHT).mapNotNull { side ->
                val name = source.names[side] ?: return@mapNotNull null
                val blend = side in sides
                Parameter("ParamBrow${suffix(side)}Spring", name, -1f, 1f, 0f, blend = blend,
                    keys = if (blend) Floats.values(-1f, 0f, 1f) else null)
            }
        }

        private fun suffix(side: Side) = if (side == Side.LEFT) "L" else "R"
    }
}
