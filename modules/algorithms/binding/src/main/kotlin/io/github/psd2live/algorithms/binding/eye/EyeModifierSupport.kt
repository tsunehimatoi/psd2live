/** Shared eye modifier helpers for fitting, knob validation, carrier scaling, and shape neutralization. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.eval.IrMeshSpaceMapping
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.MetaRigLandmarks
import io.github.psd2live.format.model.Parameter
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs

internal object EyeModifierSupport {
    val openIds = setOf("ParamEyeLOpen", "ParamEyeROpen")

    fun fits(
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

    fun knob(
        values: Map<String, JsonElement>,
        id: String,
        default: Float,
        range: ClosedFloatingPointRange<Float>,
    ): Float = (values[id]?.jsonPrimitive?.float ?: default)
        .also { require(it in range) { "Invalid eye value: $id" } } / 100f

    fun lidShapes(
        side: Side,
        lid: EyeRig.EyeMesh,
        layerId: String,
        rigPositions: FloatArray,
        frame: Bounds,
        motion: FittedEyeMotion,
        options: EyeOptions,
    ): List<BlendBinding<MeshShape>> = if (side == Side.NONE) {
        val owner = List(rigPositions.size / 2) { i ->
            motion.sideAt(layerId, rigPositions[i * 2], rigPositions[i * 2 + 1])
        }
        motion.rigs.flatMap { (eyeSide, eye) ->
            EyeModules.lidShapes(lid, eyeSide, rigPositions, frame, eye, options, layerId).map { shape ->
                shape.copy(shapes = shape.shapes.map { form ->
                    form?.let {
                        meshShape(FloatArray(it.deltas.size) { i -> if (owner[i / 2] == eyeSide) it.deltas[i] else 0f })
                    }
                })
            }
        }
    } else motion.rigs[side]?.let {
        EyeModules.lidShapes(lid, side, rigPositions, frame, it, options, layerId)
    }.orEmpty()

    fun neutralized(
        shapes: List<BlendBinding<MeshShape>>,
        mesh: Mesh,
        parameters: List<Parameter>,
    ): List<BlendBinding<MeshShape>> {
        val rest = { id: String -> if (id in openIds) 1f else 0f }
        val defaults = parameters.associate { it.id to it.default }
        val order = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, { defaults[it] ?: 0f })
        val opacity = mesh.channels.scalarAt(Channel.OPACITY, mesh.opacity, rest)
        val multiply = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, rest)
        val screen = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, rest)
        return shapes.map { binding ->
            binding.copy(shapes = binding.shapes.map { form ->
                form?.let { MeshShape(it.deltas, order, opacity, multiply, screen) }
            })
        }
    }

    fun scaleForLoweredCarrier(
        shapes: List<BlendBinding<MeshShape>>,
        mapping: IrMeshSpaceMapping,
        parentId: String?,
        frame: Bounds,
    ): List<BlendBinding<MeshShape>> {
        val corners = mapping.localToWorld(floatArrayOf(0f, 0f, 1f, 1f))
        val carrierW = abs(corners[2] - corners[0]).coerceAtLeast(1e-4f)
        val carrierH = abs(corners[3] - corners[1]).coerceAtLeast(1e-4f)
        val refW = if (parentId == null) 1f else frame.width
        val refH = if (parentId == null) 1f else frame.height
        val sx = refW / carrierW
        val sy = refH / carrierH
        return shapes.map { binding ->
            binding.copy(shapes = binding.shapes.map { form ->
                form?.let {
                    MeshShape(Floats.wrap(FloatArray(it.deltas.size) { k ->
                        it.deltas[k] * (if (k % 2 == 0) sx else sy)
                    }), it.drawOrder, it.opacity, it.multiply, it.screen)
                }
            })
        }
    }
}
