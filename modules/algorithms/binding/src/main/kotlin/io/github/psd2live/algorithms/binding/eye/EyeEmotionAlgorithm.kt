/** Computes emotion and squint additive lid blend shapes from captured fitted eye artwork. */
package io.github.psd2live.algorithms.binding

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
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Computes the emotion and squint lid shapes from the captured fitted-eye artwork. */
class EyeEmotionAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" })
        val captured = EyeSmileInputs.decode(input.context, checkpoint)
        val source = captured.measurements
        val scope = resolveEyeModifierScope(
            input, instance, source.targets.keys, TYPE, "Eye emotion v2",
            "Eye emotion v2 cannot replace an earlier emotion on the same mesh",
        )
        val fitted = scope.fitted
        val preceding = scope.preceding
        val hasPrecedingCoupled = preceding.any { it.capability in coupled }

        val landmarks = BindingLandmarks.of(input)
        val alignment = BindingLandmarks.resolveAlignment(source.alignment, landmarks)
        val fits = fits(captured, landmarks, alignment, checkpoint)
        if (fits.isEmpty() || captured.art.layers.none { it.tag == "EYELASH" }) return ModifierModelChanges()
        val values = fitted.config["values"]?.jsonObject.orEmpty()
        val strength = knob(instance.config["values"]?.jsonObject.orEmpty(), "strength", 100f, 0f..200f)
        val options = EyeOptions(emotion = true, emotionStrength = strength)
        val artwork = EyeArtworkFitting.fit(captured.art, source.artworkStamps, fits, source.corrections) { x, y ->
            alignment?.point(x, y) ?: (x to y)
        }
        val motion = eyeMotionFactory(values, fits, artwork)

        val declared = parameters(source.parameterNames, fits.keys)
        val live = input.parameters
        val updates = instance.targets.mapNotNull { target ->
            checkpoint()
            val lidTarget = resolveEyeLidTarget(input, captured, target, "Eye emotion v2", checkpoint)
                ?: return@mapNotNull null
            val (material, layer, lid, frame, side, mesh, branch, loweredCarrier, rigPositions) = lidTarget
            val aftershock = preceding.lastOrNull { it.capability == "eye.aftershock" && target in it.targets }
            val aftershockValues = aftershock?.config?.get("values")?.jsonObject.orEmpty()
            val lidOptions = applyPrecedingEyeOptions(
                options.copy(aftershock = aftershock != null, softness = knob(aftershockValues, "softness", 100f, 0f..200f)),
                preceding, target,
            )
            val motion = motion(lidOptions)
            fun shapes(options: EyeOptions): List<BlendBinding<MeshShape>> =
                EyeModifierSupport.lidShapes(side, lid, layer.id, rigPositions, frame, motion, options)
            val bindings = shapes(lidOptions)
            if (bindings.isEmpty()) return@mapNotNull null
            if (!loweredCarrier) requireEyeLidGridUnchanged(
                mesh, side, lid, layer.id, rigPositions, frame, motion,
                "Eye emotion v2 cannot migrate edited or lowered lid geometry: ${target.id}",
            )
            val previous = neutralized(shapes(lidOptions.copy(emotion = false)), mesh, live)
            if (!loweredCarrier && !hasPrecedingCoupled && previous == mesh.shapes) {
                mesh to neutralized(bindings, mesh, live)
            } else {
                val baseParamIds = previous.mapTo(hashSetOf()) { it.parameter }
                val emotionAdded = bindings.filter { it.parameter !in baseParamIds }
                if (emotionAdded.isEmpty()) return@mapNotNull null
                require(mesh.shapes.none { existing -> emotionAdded.any { it.parameter == existing.parameter } }) {
                    "Eye emotion v2 cannot duplicate existing emotion shapes: ${target.id}"
                }
                val scaledAdded = if (!loweredCarrier) emotionAdded else {
                    val carrierModel = RigIR(input.canvas, live, deformers = branch, meshes = listOf(mesh))
                    val mapping = requireNotNull(meshSpaceMapping(carrierModel, emptyMap(), mesh.id))
                    EyeModifierSupport.scaleForLoweredCarrier(emotionAdded, mapping, material.parent, frame)
                }
                mesh to (mesh.shapes + neutralized(scaledAdded, mesh, live))
            }
        }

        val additions = requireCompatibleParameterAdditions(input, declared) {
            "Incompatible eye emotion parameter: ${it.id}"
        }
        val meshes = updates.map { (mesh, shapes) ->
            ModifierObjectUpdate(mesh, mesh.copy(shapes = shapes))
        }
        val treeChange = appendParameterTreeGroupChange(
            input, instance, ModifierParameterGroups.EYES, source.folderName,
            eyeParameterIds + declared.map { it.id }, additions.mapTo(hashSetOf()) { it.id },
        )
        return ModifierModelChanges(parameters = ModifierObjectChanges(added = additions),
            meshes = ModifierObjectChanges(updated = meshes),
            parameterTree = treeChange)
    }

    private fun neutralized(shapes: List<BlendBinding<MeshShape>>, mesh: Mesh,
                            parameters: List<Parameter>): List<BlendBinding<MeshShape>> =
        EyeModifierSupport.neutralized(shapes, mesh, parameters)

    companion object {
        const val TYPE = "eye.emotion"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.6579652e656d6f74696f6e.v2/emotion"
        val WRITES = setOf("mesh", "parameter", "hierarchy")
        private val coupled = setOf("eye.gaze-lid", "brow.lid-coupling", "mouth.cheek-lid")
        val optionalUpstream = coupled + setOf(TYPE, "eye.wide", "eye.smile", "eye.aftershock")
        private val openIds = EyeModifierSupport.openIds
        private val eyeParameterIds = openIds.toList() + listOf("ParamEyeBallX", "ParamEyeBallY", "ParamEyeBallForm",
            "ParamEyeLSmile", "ParamEyeRSmile")

        fun parameters(context: ModifierAlgorithmContext): List<Parameter> {
            val captured = EyeSmileInputs.decode(context) {}
            if (captured.art.layers.none { it.tag == "EYELASH" }) return emptyList()
            val fits = fits(captured, null, captured.measurements.alignment) {}
            return if (fits.isEmpty()) emptyList() else parameters(captured.measurements.parameterNames, fits.keys)
        }

        private fun parameters(names: Map<String, String>, fitted: Set<Side>) =
            listOf("Form" to -1f, "Squint" to 0f).flatMap { (suffix, min) ->
                listOf(Side.LEFT to "L", Side.RIGHT to "R").map { (side, letter) ->
                    val id = "ParamEye$letter$suffix"
                    // These axes drive additive shapes exclusively and rest at zero.
                    // Cubism keeps the undriven side ordinary when only one eye is fitted.
                    val blend = side in fitted
                    val keys = if (!blend) null else if (min < 0f) floatArrayOf(min, 0f, 1f) else floatArrayOf(0f, 1f)
                    Parameter(id, names.getValue(id), min, 1f, 0f, blend = blend, keys = keys?.let(Floats::wrap))
                }
            }

        private fun fits(
            captured: EyeSmileInputs.Companion.Decoded,
            landmarks: MetaRigLandmarks?,
            alignment: EyeFittedInputs.Alignment?,
            checkpoint: () -> Unit,
        ): Map<Side, EyeFit> = EyeModifierSupport.fits(captured, landmarks, alignment, checkpoint)

        private fun knob(values: Map<String, JsonElement>, id: String, default: Float, range: ClosedFloatingPointRange<Float>) =
            EyeModifierSupport.knob(values, id, default, range)
    }
}
