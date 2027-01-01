/** Computes emotion and squint additive lid blend shapes from captured fitted eye artwork. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.meshSpaceMapping
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*

/** Computes the emotion and squint lid shapes from the captured fitted-eye artwork. */
class EyeEmotionAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" })
        val captured = EyeSmileInputs.decode(input.context, checkpoint)
        val source = captured.measurements
        val scaffold = instance.config.getValue("scaffold")
        val targets = instance.targets.toSet()
        require(source.targets.keys.all { ModifierTarget("mesh", it) in targets })
        require(input.providers("rig.scaffold").any {
            it.instanceId == scaffold.jsonPrimitive.content && it.version == 2 && it.targets.containsAll(targets)
        }) { "Eye emotion v2 requires a version 2 source scaffold" }
        val fitted = requireNotNull(input.providers("eye/fitted").singleOrNull {
            it.instanceId == instance.config.getValue("base").jsonPrimitive.content && it.targets.containsAll(targets)
        }) { "Missing fitted eye provider" }
        require(fitted.version in 1..4) { "Eye emotion v2 requires fitted eyes v1..v4" }
        val preceding = input.upstream.filter { it.config["scaffold"] == scaffold && it.targets.any(targets::contains) }
        require(preceding.none { it.capability == TYPE }) {
            "Eye emotion v2 cannot replace an earlier emotion on the same mesh"
        }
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
        val motions = HashMap<EyeOptions, FittedEyeMotion>()
        fun motion(options: EyeOptions) = motions.getOrPut(options) {
            FittedEyeMotion(fits.mapValues { (side, fit) ->
                EyeRig(fit.copy(artwork = artwork[side]), knob(values, "lowerShare", 5f, 0f..50f),
                    knob(values, "roundness", 100f, 40f..160f), knob(values, "lashSquash", 60f, 20f..100f),
                    options.smileArc, options.smilePush, options.wideLift)
            }, options)
        }

        val declared = parameters(source.parameterNames, fits.keys)
        val live = input.parameters
        val updates = instance.targets.mapNotNull { target ->
            checkpoint()
            val material = source.targets[target.id] ?: return@mapNotNull null
            val layer = captured.art.layerForTarget(target.id)
            val lid = EyeModules.meshOf(layer.tag, layer.role) ?: return@mapNotNull null
            val frame = material.frame.let { Bounds(it.left, it.top, it.right, it.bottom) }
            val side = Side.valueOf(layer.side)
            val mesh = requireNotNull(input.mesh(target.id)) { "Missing fitted lid: ${target.id}" }
            val branch = input.parentsOfMesh(target.id)
            val loweredCarrier = mesh.parent != material.parent
            require(!loweredCarrier || (mesh.parent != null && (material.parent == null || branch.any { it.id == material.parent }))) {
                "Eye emotion v2 cannot migrate a fitted lid carrier: ${target.id}"
            }
            val rigPositions = IncomingRigMesh.rigPositionsThroughCarrier(input, mesh, frame, material.parent, branch, checkpoint)
            val wide = preceding.lastOrNull { it.capability == "eye.wide" && target in it.targets }
            val smile = preceding.lastOrNull { it.capability == "eye.smile" && target in it.targets }
            val wideValues = wide?.config?.get("values")?.jsonObject.orEmpty()
            val smileValues = smile?.config?.get("values")?.jsonObject.orEmpty()
            val aftershock = preceding.lastOrNull { it.capability == "eye.aftershock" && target in it.targets }
            val aftershockValues = aftershock?.config?.get("values")?.jsonObject.orEmpty()
            val lidOptions = options.copy(
                aftershock = aftershock != null, softness = knob(aftershockValues, "softness", 100f, 0f..200f),
                wide = wide != null, wideLift = knob(wideValues, "lift", 10f, 0f..80f),
                smile = smile != null, smileArc = .12f * knob(smileValues, "arch", 100f, 0f..200f),
                smilePush = knob(smileValues, "push", 50f, 0f..100f),
            )
            val motion = motion(lidOptions)
            fun shapes(options: EyeOptions): List<BlendBinding<MeshShape>> = if (side == Side.NONE) {
                val owner = List(rigPositions.size / 2) { i ->
                    motion.sideAt(layer.id, rigPositions[i * 2], rigPositions[i * 2 + 1])
                }
                motion.rigs.flatMap { (eyeSide, eye) ->
                    EyeModules.lidShapes(lid, eyeSide, rigPositions, frame, eye, options, layer.id).map { shape ->
                        shape.copy(shapes = shape.shapes.map { form -> form?.let {
                            meshShape(FloatArray(it.deltas.size) { i -> if (owner[i / 2] == eyeSide) it.deltas[i] else 0f })
                        } })
                    }
                }
            } else motion.rigs[side]?.let { EyeModules.lidShapes(lid, side, rigPositions, frame, it, options, layer.id) }.orEmpty()
            val bindings = shapes(lidOptions)
            if (bindings.isEmpty()) return@mapNotNull null
            if (!loweredCarrier) {
                val expected = if (side == Side.NONE) EyeModules.pairedLidGrid(lid, layer.id, rigPositions, frame, motion)
                else EyeModules.lidGrid(lid, side, rigPositions, frame, motion.rigs.getValue(side), motion.options, layer.id)
                require(mesh.offsets == expected || (expected != null &&
                    expected.axes.all { axis -> mesh.offsets?.axes?.any { it.parameter == axis.parameter } == true })) {
                    "Eye emotion v2 cannot migrate edited or lowered lid geometry: ${target.id}"
                }
            }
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
                    val corners = mapping.localToWorld(floatArrayOf(0f, 0f, 1f, 1f))
                    val carrierW = kotlin.math.abs(corners[2] - corners[0]).coerceAtLeast(1e-4f)
                    val carrierH = kotlin.math.abs(corners[3] - corners[1]).coerceAtLeast(1e-4f)
                    val refW = if (material.parent == null) 1f else frame.width
                    val refH = if (material.parent == null) 1f else frame.height
                    val sx = refW / carrierW
                    val sy = refH / carrierH
                    emotionAdded.map { binding ->
                        binding.copy(shapes = binding.shapes.map { form ->
                            form?.let {
                                MeshShape(Floats.wrap(FloatArray(it.deltas.size) { k ->
                                    it.deltas[k] * (if (k % 2 == 0) sx else sy)
                                }), it.drawOrder, it.opacity, it.multiply, it.screen)
                            }
                        })
                    }
                }
                mesh to (mesh.shapes + neutralized(scaledAdded, mesh, live))
            }
        }

        val additions = declared.filter { parameter ->
            val existing = input.parameter(parameter.id)
            require(existing == null || existing.copy(name = parameter.name) == parameter) {
                "Incompatible eye emotion parameter: ${parameter.id}"
            }
            existing == null
        }
        val meshes = updates.map { (mesh, shapes) ->
            ModifierObjectUpdate(mesh, mesh.copy(shapes = shapes))
        }
        val tree = input.parameterTree
        val folder = ParameterNode.Group(ModifierParameterGroups.resolveId(instance, ModifierParameterGroups.EYES),
            source.folderName, true, (eyeParameterIds + declared.map { it.id }).map {
                ParameterNode.Param(it)
            })
        val updatedTree = BindingMerge.appendTree(RigIR(input.canvas, live, parameterTree = tree), listOf(folder), additions.mapTo(hashSetOf()) { it.id },
            instance.outputAliases.keys.any { it.startsWith("parameter-folder:") })
        return ModifierModelChanges(parameters = ModifierObjectChanges(added = additions),
            meshes = ModifierObjectChanges(updated = meshes),
            parameterTree = updatedTree.takeIf { it != tree }?.let { ModifierFieldChange(tree, it) })
    }

    private fun neutralized(shapes: List<BlendBinding<MeshShape>>, mesh: Mesh,
                            parameters: List<Parameter>): List<BlendBinding<MeshShape>> {
        val rest = { id: String -> if (id in openIds) 1f else 0f }
        val defaults = parameters.associate { it.id to it.default }
        val order = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, { defaults[it] ?: 0f })
        val opacity = mesh.channels.scalarAt(Channel.OPACITY, mesh.opacity, rest)
        val multiply = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, rest)
        val screen = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, rest)
        return shapes.map { binding -> binding.copy(shapes = binding.shapes.map { form ->
            form?.let { MeshShape(it.deltas, order, opacity, multiply, screen) }
        }) }
    }

    companion object {
        const val TYPE = "eye.emotion"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.6579652e656d6f74696f6e.v2/emotion"
        val WRITES = setOf("mesh", "parameter", "hierarchy")
        private val coupled = setOf("eye.gaze-lid", "brow.lid-coupling", "mouth.cheek-lid")
        val optionalUpstream = coupled + setOf(TYPE, "eye.wide", "eye.smile", "eye.aftershock")
        private val openIds = setOf("ParamEyeLOpen", "ParamEyeROpen")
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
        ): Map<Side, EyeFit> {
            val source = captured.measurements
            val faceCenterX = BindingLandmarks.resolveFaceCenterX(source.faceCenterX, landmarks)
            return EyeFitting.fit(captured.art, faceCenterX) { x, y ->
                alignment?.point(x, y) ?: (x to y)
            }.fits.mapValues { (side, fit) ->
                checkpoint()
                BindingLandmarks.resolveEyeFit(fit.moved(source.moves[side.name].orEmpty()), side, captured.art, alignment, landmarks)
            }
        }

        private fun knob(values: Map<String, JsonElement>, id: String, default: Float, range: ClosedFloatingPointRange<Float>) =
            (values[id]?.jsonPrimitive?.float ?: default).also { require(it in range) { "Invalid eye value: $id" } } / 100f
    }
}
