/** Evaluates 1D/2D parameter controller pads with asymmetric negative/center/positive targets. */
package io.github.psd2live.core

import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId

/** A target can use any three points in its range, including an inverted or asymmetric response. */
data class ParameterControlTarget(val parameterId: String, val negative: Float, val center: Float, val positive: Float)

class ParameterController(
    horizontal: List<ParameterControlTarget>,
    vertical: List<ParameterControlTarget> = emptyList(),
) {
    private val horizontal = horizontal.toList()
    private val vertical = vertical.toList()

    init {
        val targets = this.horizontal + this.vertical
        require(targets.size in 1..256 && targets.distinctBy { it.parameterId }.size == targets.size) {
            "Use 1..256 different controller targets"
        }
    }

    /** Evaluates the pad or slider in normalized coordinates, with zero at the configured center. */
    fun pose(x: Float, y: Float, parameters: List<Parameter>): Map<ParameterId, Float> {
        require(x.isFinite() && x in -1f..1f && y.isFinite() && y in -1f..1f) { "Controller axes must be within -1..1" }
        val definitions = parameters.associateBy { it.id.raw }
        return buildMap {
            for ((targets, axis) in listOf(horizontal to x, vertical to y)) {
                for (target in targets) {
                    val parameter = requireNotNull(definitions[target.parameterId]) { "Missing controller parameter: ${target.parameterId}" }
                    require(listOf(target.negative, target.center, target.positive).all { it in parameter.min..parameter.max }) {
                        "Controller settings are out of range for ${target.parameterId}"
                    }
                    val end = if (axis < 0f) target.negative else target.positive
                    val amount = kotlin.math.abs(axis).toDouble()
                    put(parameter.id, (target.center * (1.0 - amount) + end * amount).toFloat())
                }
            }
        }
    }
}
