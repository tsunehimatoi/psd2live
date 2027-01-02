/** Modifier plugin applying depth parallax and opening-dependent shading to interior mouth meshes. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.ModifierObjectUpdate
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.ReadingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.meshGridDefaultDeltas
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Rgb
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Applies depth parallax and opening-dependent shading to the existing interior mouth meshes. */
class MouthDepthAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" })
        val context = input.context
        require(context.values.getValue("schema").jsonPrimitive.content == "mouth-depth/1")
        val scaffold = instance.config.getValue("scaffold").jsonPrimitive.content
        val base = instance.config.getValue("base").jsonPrimitive.content
        val structure = input.requireScaffoldV2(scaffold, instance.targets) {
            "Mouth interior depth v2 requires a shared v2 scaffold"
        }
        require(input.hasCompatibleProvider("mouth/fitted", base, instance.targets, 1..2)) {
            "Mouth interior depth v2 requires a compatible fitted mouth"
        }
        val face = instance.config.getValue("dependencies").jsonObject.getValue("face/legacy").jsonPrimitive.content
        require(input.hasCompatibleProvider("face/legacy", face, instance.targets)) {
            "Mouth interior depth v2 requires a bound head provider"
        }
        val measurements = MouthFittedInputs.decode(ModifierAlgorithmContext(
            context.values.getValue("source").jsonObject, context.resources, context.upstream))
        val vertices = requireNotNull(measurements.sourceVertices)
        val raw = ScaffoldMeshContext.decodeRawMeshes(vertices.resource, checkpoint)
        val landmarks = BindingLandmarks.of(input)
        val capturedAperture = measurements.layers.values.firstOrNull { it.tag in setOf("MOUTH", "MOUTH_OPEN") && it.role == null }
            ?.let { it.aperture ?: it.bounds }
        val amount = instance.config["values"]?.jsonObject?.get("depth")?.jsonPrimitive?.float ?: 100f
        require(amount in 0f..200f)
        val source = BindingLandmarks.resolveMouthSource(measurements.source, capturedAperture, landmarks)
            ?: return ModifierModelChanges()
        val mouth = source.copy(options = source.options.copy(depth = true, depthAmount = amount / 100f)).rig()
        val scaffoldInstance = structure.toInstance(scaffold)
        val targets = context.values.getValue("interior").jsonObject
        require(targets.keys == measurements.layers.keys && targets.keys == vertices.targets.keys)
        val updates = targets.mapNotNull { (id, descriptor) ->
            checkpoint()
            require(ModifierTarget("mesh", id) in instance.targets)
            val layer = measurements.layers.getValue(id)
            val target = vertices.targets.getValue(id)
            val mesh = requireNotNull(input.mesh(id))
            val frame = layer.frame
            val parent = target.parent?.let { ScaffoldBinding.deformerId(scaffoldInstance, id, it) }
            val geometry = requireNotNull(mesh.geometry)
            require(BindingWrap.hasAncestor(input, mesh.parent, parent) &&
                geometry.positions.size >= 2 && geometry.positions.size % 2 == 0) {
                "Mouth interior depth v2 requires an unedited source frame: $id"
            }
            val points = IncomingRigMesh.rigPositionsThroughCarrier(input, mesh, frame, parent, checkpoint = checkpoint)

            val data = descriptor.jsonObject
            val depth = data.getValue("depth").jsonPrimitive.float
            val shaded = if (data.getValue("shade").jsonPrimitive.boolean) shade(mesh) else mesh
            val after = if (depth == 0f) shaded else {
                parallax(input, shaded, mouth, points, frame, target.parent, parent, depth, checkpoint)
            }
            after.takeIf { it != mesh }?.let { ModifierObjectUpdate(mesh, it) }
        }
        return ModifierModelChanges(meshes = ModifierObjectChanges(updated = updates))
    }

    private fun shade(mesh: Mesh): Mesh {
        require(Channel.MULTIPLY_COLOR !in mesh.channels && mesh.multiply == Rgb.White &&
            mesh.shapes.all { binding -> binding.shapes.all { it == null || it.multiply == Rgb.White } }) { "Mouth interior depth v2 requires an unshaded source mesh: ${mesh.id}" }
        fun color(value: Float) = Rgb(value, value * .97f, value * .97f)
        val cells = listOf(.72f, .82f, 1f).mapIndexed { index, value ->
            KeyCell<ChannelValue>(Ints.values(index), ChannelValue.Color(color(value)))
        }
        return mesh.copy(channels = mesh.channels + (Channel.MULTIPLY_COLOR to KeyGrid(
            listOf(KeyAxis("ParamMouthOpenY", Floats.values(0f, .25f, 1f))), cells)),
            shapes = mesh.shapes.map { binding ->
                binding.copy(shapes = binding.shapes.map { it?.copy(multiply = color(.72f)) })
            })
    }

    private fun parallax(
        input: ModifierEvaluationInput,
        mesh: Mesh,
        mouth: MouthRig,
        points: FloatArray,
        frame: Bounds,
        canonicalParent: String?,
        capturedParent: String?,
        depth: Float,
        checkpoint: () -> Unit,
    ): Mesh {
        val parameters = input.parameters
        require(parameters.any { it.id == "ParamAngleX" && !it.blend } &&
            parameters.any { it.id == "ParamAngleY" && !it.blend }) {
            "Mouth interior depth v2 requires bound head angles"
        }
        val defaults = parameters.associate { it.id to it.default }
        val rest: (String) -> Float = { axis -> if (axis in setOf("ParamEyeLOpen", "ParamEyeROpen")) 1f else 0f }
        val order = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, { defaults[it] ?: 0f })
        val opacity = mesh.channels.scalarAt(Channel.OPACITY, mesh.opacity, rest)
        val multiply = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, rest)
        val screen = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, rest)
        val rawShifts = mouth.depthShapes(points, frame, depth, "ParamAngleX", "ParamAngleY")
        val shifts = if (BindingWrap.isDirectParent(mesh.parent, capturedParent)) {
            val neutral = meshGridDefaultDeltas(mesh, rest)
            rawShifts.map { binding ->
                binding.copy(shapes = binding.shapes.map { form ->
                    form?.let {
                        val src = it.deltas.shared()
                        val delta = if (neutral == null) it.deltas else Floats.wrap(FloatArray(points.size) { i -> src[i] + neutral[i] })
                        MeshShape(delta, order, opacity, multiply, screen)
                    }
                })
            }
        } else {
            val neutralized = rawShifts.map { binding ->
                binding.copy(shapes = binding.shapes.map { form ->
                    form?.let { MeshShape(it.deltas, order, opacity, multiply, screen) }
                })
            }
            val positions = mouthLayerPositions(points, frame, canonicalParent, checkpoint)
            mouthProjectShapes(input, parameters, mesh, canonicalParent, capturedParent,
                points, positions, frame, null, neutralized, checkpoint)
        }
        // Defer blend-shape lowering to the Cubism compile boundary (RigIrCompiler -> CubismBlendShapes)
        // so depth-parallax ParamAngleX/ParamAngleY shapes stay native additive RigIR shapes mid-stack.
        return mesh.copy(shapes = mesh.shapes + shifts)
    }

    companion object {
        const val TYPE = "mouth.interior-depth"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.6d6f7574682e696e746572696f722d6465707468.v2/depth"
        val optionalUpstream = setOf("face/fitted", "face.depth-turn", "mouth.outline", "mouth.vowel",
            "mouth.capture", "mouth.tongue", "mouth.jaw", "mouth.cheek-lid")
    }
}
