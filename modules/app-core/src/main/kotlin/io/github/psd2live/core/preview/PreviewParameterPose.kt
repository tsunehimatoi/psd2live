/** Helpers that clamp/wrap composed preview poses and apply pointer tracking in-place or on dense arrays. */
package io.github.psd2live.core

import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId

private fun boundParameterValue(parameter: Parameter, value: Float): Float =
    if (!value.isFinite()) parameter.default
    else if (parameter.repeat) MotionLoops.wrap(value, parameter.min, parameter.max)
    else value.coerceIn(parameter.min, parameter.max)

/**
 * Bound the composed pose, after motion, tracking and physics have contributed. A repeating parameter wraps, as the
 * runtime plays it, so a motion may key it turns past its range.
 */
fun boundedPreviewPose(values: Map<ParameterId, Float>, parameters: List<Parameter>): Map<ParameterId, Float> {
    var bounded: MutableMap<ParameterId, Float>? = null
    for (parameter in parameters) {
        val value = values[parameter.id] ?: continue
        val next = boundParameterValue(parameter, value)
        if (next != value) {
            if (bounded == null) bounded = values.toMutableMap()
            bounded[parameter.id] = next
        }
    }
    return bounded ?: values
}

fun boundPreviewPoseInPlace(pose: MutableMap<ParameterId, Float>, parameters: List<Parameter>) {
    for (i in parameters.indices) {
        val parameter = parameters[i]
        val value = pose[parameter.id] ?: continue
        val next = boundParameterValue(parameter, value)
        if (next != value) pose[parameter.id] = next
    }
}

private val trackingBindingIds: Array<ParameterId> =
    Array(CUBISM_POINTER_TRACKING_BINDINGS.size) { ParameterId(CUBISM_POINTER_TRACKING_BINDINGS[it].parameterId) }

private inline fun forEachPointerAxis(
    x: Float,
    y: Float,
    locked: Set<ParameterId>,
    smooth: PreviewAnimationClock?,
    apply: (ParameterId, Float) -> Unit,
) {
    if (smooth != null) {
        if (StandardParameters.ANGLE_X !in locked) apply(StandardParameters.ANGLE_X, smooth.followX * 38f)
        if (StandardParameters.ANGLE_Y !in locked) apply(StandardParameters.ANGLE_Y, -smooth.followY * 24f)
        if (StandardParameters.BODY_X !in locked) apply(StandardParameters.BODY_X, smooth.bodyX * 8f)
        if (StandardParameters.BODY_Y !in locked) apply(StandardParameters.BODY_Y, -smooth.bodyY * 8f)
        if (StandardParameters.EYE_BALL_X !in locked) apply(StandardParameters.EYE_BALL_X, smooth.followX)
        if (StandardParameters.EYE_BALL_Y !in locked) apply(StandardParameters.EYE_BALL_Y, -smooth.followY)
    } else {
        val bindings = CUBISM_POINTER_TRACKING_BINDINGS
        for (i in bindings.indices) {
            val id = trackingBindingIds[i]
            if (id in locked) continue
            val binding = bindings[i]
            apply(id, x * binding.xScale + y * binding.yScale)
        }
    }
}

fun applyPointerPreviewPoseInPlace(
    pose: MutableMap<ParameterId, Float>,
    x: Float,
    y: Float,
    parameters: List<Parameter>,
    paramById: Map<ParameterId, Parameter>,
    tracking: Boolean,
    locked: Set<ParameterId> = emptySet(),
    smooth: PreviewAnimationClock? = null,
) {
    if (tracking) {
        forEachPointerAxis(x, y, locked, smooth) { id, offset ->
            paramById[id]?.let { pose[id] = it.default + offset }
        }
    }
    boundPreviewPoseInPlace(pose, parameters)
}

/** Zero-allocation dense-array pointer preview + clamping matching [applyPointerPreviewPoseInPlace]. */
fun applyPointerPreviewPoseArray(
    values: FloatArray,
    x: Float,
    y: Float,
    parameters: List<Parameter>,
    indexByRaw: Map<String, Int>,
    tracking: Boolean,
    locked: Set<ParameterId> = emptySet(),
    smooth: PreviewAnimationClock? = null,
) {
    if (tracking) {
        forEachPointerAxis(x, y, locked, smooth) { id, offset ->
            val idx = indexByRaw[id.raw] ?: return@forEachPointerAxis
            values[idx] = parameters[idx].default + offset
        }
    }
    for (i in parameters.indices) {
        values[i] = boundParameterValue(parameters[i], values[i])
    }
}

/** Tracking owns its axes; an old inspector pose must not be added to the look target. */
fun pointerPreviewPose(
    values: Map<ParameterId, Float>, x: Float, y: Float, parameters: List<Parameter>,
    tracking: Boolean, locked: Set<ParameterId> = emptySet(), smooth: PreviewAnimationClock? = null,
): Map<ParameterId, Float> {
    if (!tracking) return boundedPreviewPose(values, parameters)
    val pose = HashMap<ParameterId, Float>(maxOf(values.size, parameters.size) * 2).apply { putAll(values) }
    val byId = HashMap<ParameterId, Parameter>(parameters.size * 2)
    for (i in parameters.indices) {
        val p = parameters[i]
        byId[p.id] = p
    }
    applyPointerPreviewPoseInPlace(pose, x, y, parameters, byId, tracking = true, locked = locked, smooth = smooth)
    return pose
}
