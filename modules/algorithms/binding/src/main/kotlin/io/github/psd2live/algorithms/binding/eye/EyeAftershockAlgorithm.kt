/** Computes blink aftershock lid shapes and physics pendulums from fitted eye artwork. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.algorithms.physics.PhysicsInput
import io.github.psd2live.algorithms.physics.PhysicsNormalization
import io.github.psd2live.algorithms.physics.PhysicsOutput
import io.github.psd2live.algorithms.physics.PhysicsSegment
import io.github.psd2live.algorithms.physics.PhysicsSourceType
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.ModifierObjectUpdate
import io.github.psd2live.core.modifier.ModifierParameterGroups
import io.github.psd2live.core.modifier.ReadingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.eval.meshSpaceMapping
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.MetaRigLandmarks
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.PhysicsGroup
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Computes the blink spring's lid shapes and pendulums from the captured fitted-eye artwork. */
class EyeAftershockAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" })
        val captured = EyeSmileInputs.decode(sourceContext(input.context), checkpoint)
        val source = captured.measurements
        val scope = resolveEyeModifierScope(
            input, instance, source.targets.keys, TYPE, "Blink aftershock v2",
            "Blink aftershock v2 cannot replace an earlier aftershock on the same mesh",
        )
        val fitted = scope.fitted
        val preceding = scope.preceding

        val landmarks = BindingLandmarks.of(input)
        val alignment = BindingLandmarks.resolveAlignment(source.alignment, landmarks)
        val fits = fits(captured, landmarks, alignment, checkpoint)
        if (fits.isEmpty() || captured.art.layers.none { it.tag == "EYELASH" }) return ModifierModelChanges()
        val values = fitted.config["values"]?.jsonObject.orEmpty()
        val softness = knob(instance.config["values"]?.jsonObject.orEmpty(), "softness", 100f, 0f..200f)
        val options = EyeOptions(aftershock = true, softness = softness)
        val artwork = EyeArtworkFitting.fit(captured.art, source.artworkStamps, fits, source.corrections) { x, y ->
            alignment?.point(x, y) ?: (x to y)
        }
        val motion = eyeMotionFactory(values, fits, artwork)

        val declared = parameters(source, fits.keys)
        val live = input.parameters
        val additions = requireCompatibleParameterAdditions(input, declared) {
            "Incompatible blink aftershock parameter: ${it.id}"
        }
        val updates = instance.targets.mapNotNull { target ->
            checkpoint()
            val lidTarget = resolveEyeLidTarget(input, captured, target, "Blink aftershock v2", checkpoint)
                ?: return@mapNotNull null
            val (material, layer, lid, frame, side, mesh, branch, loweredCarrier, rigPositions) = lidTarget
            requireNotNull(mesh.geometry)
            val motion = motion(applyPrecedingEyeOptions(options, preceding, target))
            val shapes = EyeModifierSupport.lidShapes(side, lid, layer.id, rigPositions, frame, motion, options)
            if (shapes.isEmpty()) return@mapNotNull null
            if (!loweredCarrier) requireEyeLidGridUnchanged(
                mesh, side, lid, layer.id, rigPositions, frame, motion,
                "Blink aftershock v2 cannot migrate edited or lowered lid geometry: ${target.id}",
            )
            val model = RigIR(input.canvas, live, deformers = branch, meshes = listOf(mesh))
            val mapping = requireNotNull(meshSpaceMapping(model, emptyMap(), mesh.id))
            val scaledShapes = if (!loweredCarrier) shapes
            else EyeModifierSupport.scaleForLoweredCarrier(shapes, mapping, material.parent, frame)
            val generated = neutralized(scaledShapes, mesh, live)
            ModifierObjectUpdate(mesh, mesh.copy(shapes = mesh.shapes + generated))
        }

        val treeChange = appendParameterTreeGroupChange(
            input, instance, ModifierParameterGroups.PHYSICS, input.context.values.getValue("folder").jsonPrimitive.content,
            declared.map { it.id }, additions.mapTo(hashSetOf()) { it.id },
        )
        val physics = physicsChanges(input, instance, (live + additions).mapTo(hashSetOf()) { it.id })
        return ModifierModelChanges(parameters = ModifierObjectChanges(added = additions),
            meshes = ModifierObjectChanges(updated = updates), physicsGroups = physics,
            parameterTree = treeChange)
    }

    private fun neutralized(shapes: List<BlendBinding<MeshShape>>, mesh: Mesh,
                            parameters: List<Parameter>): List<BlendBinding<MeshShape>> =
        EyeModifierSupport.neutralized(shapes, mesh, parameters)

    private fun physicsChanges(input: ModifierEvaluationInput, instance: RigModifierInstance,
                               available: Set<String>): ModifierObjectChanges<PhysicsGroup> {
        val names = input.context.values.getValue("physicsNames").jsonArray.map { it.jsonPrimitive.content }
        val rules = settings(names).filter { rule -> rule.parameters.all { it in available } }
        return mergePhysicsEditSlots(
            input, instance, rules, available,
            unknownSlotMessage = { "Unavailable blink aftershock physics slot" },
            invalidSlotMessage = { "Invalid blink aftershock physics inputs or outputs" },
            conflictSlotMessage = { _, group -> "Conflicting blink aftershock physics group: ${group.id}" },
        )
    }

    companion object {
        const val TYPE = "eye.aftershock"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.6579652e616674657273686f636b.v2/aftershock"
        val WRITES = setOf("mesh", "parameter", "hierarchy", "physics")
        private val coupled = setOf("eye.gaze-lid", "eye.emotion", "brow.lid-coupling", "mouth.cheek-lid")
        val optionalUpstream = coupled + setOf(TYPE, "eye.wide", "eye.smile")

        fun context(source: ModifierAlgorithmContext, folder: String, physicsNames: List<String>) =
            ModifierAlgorithmContext(buildJsonObject {
                put("schema", "eye-aftershock/1")
                put("source", source.values)
                put("folder", folder)
                put("physicsNames", JsonArray(physicsNames.map(::JsonPrimitive)))
            }, source.resources)

        fun parameters(context: ModifierAlgorithmContext): List<Parameter> {
            val captured = EyeSmileInputs.decode(sourceContext(context)) {}
            if (captured.art.layers.none { it.tag == "EYELASH" }) return emptyList()
            val fits = fits(captured, null, captured.measurements.alignment) {}
            return if (fits.isEmpty()) emptyList() else parameters(captured.measurements, fits.keys)
        }

        private fun sourceContext(context: ModifierAlgorithmContext): ModifierAlgorithmContext {
            require(context.values.keys == setOf("schema", "source", "folder", "physicsNames") &&
                context.values.getValue("schema").jsonPrimitive.content == "eye-aftershock/1") { "Unsupported blink aftershock input schema" }
            return ModifierAlgorithmContext(context.values.getValue("source").jsonObject, context.resources)
        }

        private fun fits(
            captured: EyeSmileInputs.Companion.Decoded,
            landmarks: MetaRigLandmarks?,
            alignment: EyeFittedInputs.Alignment?,
            checkpoint: () -> Unit,
        ): Map<Side, EyeFit> = EyeModifierSupport.fits(captured, landmarks, alignment, checkpoint)

        private fun parameters(source: EyeSmileInputs, fitted: Set<Side>) = listOf(Side.LEFT to "L", Side.RIGHT to "R").map { (side, code) ->
            val id = "ParamEye${code}Bounce"
            val blend = side in fitted
            Parameter(id, source.parameterNames.getValue(id), -1f, 1f, 0f, blend = blend,
                keys = if (blend) Floats.wrap(floatArrayOf(-1f, 0f, 1f)) else null)
        }

        private fun settings(names: List<String>) = listOf("L", "R").mapIndexed { index, side ->
            RigPhysicsEdit(id = "PhysicsEye${side}Bounce", name = names[index],
                inputs = listOf(PhysicsInput("ParamEye${side}Open", 100f, PhysicsSourceType.X)),
                outputs = listOf(PhysicsOutput("ParamEye${side}Bounce", 2, 1.4f)),
                segments = listOf(PhysicsSegment(1f, 0.9f, 0.6f, 1.6f), PhysicsSegment(1.2f, 0.85f, 0.45f, 1.8f)),
                normalization = PhysicsNormalization(-1f, 0f, 1f, -10f, 0f, 10f))
        }

        private fun knob(values: Map<String, JsonElement>, id: String, default: Float, range: ClosedFloatingPointRange<Float>) =
            EyeModifierSupport.knob(values, id, default, range)
    }
}
