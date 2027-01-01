/** Helpers that clamp/wrap composed preview poses and apply pointer tracking in-place or on dense arrays. */
package io.github.psd2live.core

import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId

/**
 * Bound the composed pose, after motion, tracking and physics have contributed. A repeating parameter wraps, as the
 * runtime plays it, so a motion may key it turns past its range.
 */
fun boundedPreviewPose(values: Map<ParameterId, Float>, parameters: List<Parameter>): Map<ParameterId, Float> {
    var bounded: MutableMap<ParameterId, Float>? = null
    for (parameter in parameters) {
        val value = values[parameter.id] ?: continue
        val next = if (!value.isFinite()) parameter.default
            else if (parameter.repeat) MotionLoops.wrap(value, parameter.min, parameter.max)
            else value.coerceIn(parameter.min, parameter.max)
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
        val next = if (!value.isFinite()) parameter.default
            else if (parameter.repeat) MotionLoops.wrap(value, parameter.min, parameter.max)
            else value.coerceIn(parameter.min, parameter.max)
        if (next != value) pose[parameter.id] = next
    }
}

private val trackingBindingIds: Array<ParameterId> =
    Array(CUBISM_POINTER_TRACKING_BINDINGS.size) { ParameterId(CUBISM_POINTER_TRACKING_BINDINGS[it].parameterId) }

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
        if (smooth != null) {
            fun applyAxis(id: ParameterId, offset: Float) {
                if (id !in locked) paramById[id]?.let { pose[id] = it.default + offset }
            }
            applyAxis(StandardParameters.ANGLE_X, smooth.followX * 38f)
            applyAxis(StandardParameters.ANGLE_Y, -smooth.followY * 24f)
            applyAxis(StandardParameters.BODY_X, smooth.bodyX * 8f)
            applyAxis(StandardParameters.BODY_Y, -smooth.bodyY * 8f)
            applyAxis(StandardParameters.EYE_BALL_X, smooth.followX)
            applyAxis(StandardParameters.EYE_BALL_Y, -smooth.followY)
        } else {
            val bindings = CUBISM_POINTER_TRACKING_BINDINGS
            for (i in bindings.indices) {
                val id = trackingBindingIds[i]
                if (id in locked) continue
                val parameter = paramById[id] ?: continue
                val binding = bindings[i]
                pose[id] = parameter.default + x * binding.xScale + y * binding.yScale
            }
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
        if (smooth != null) {
            fun applyAxis(id: ParameterId, offset: Float) {
                if (id !in locked) {
                    val idx = indexByRaw[id.raw] ?: return
                    values[idx] = parameters[idx].default + offset
                }
            }
            applyAxis(StandardParameters.ANGLE_X, smooth.followX * 38f)
            applyAxis(StandardParameters.ANGLE_Y, -smooth.followY * 24f)
            applyAxis(StandardParameters.BODY_X, smooth.bodyX * 8f)
            applyAxis(StandardParameters.BODY_Y, -smooth.bodyY * 8f)
            applyAxis(StandardParameters.EYE_BALL_X, smooth.followX)
            applyAxis(StandardParameters.EYE_BALL_Y, -smooth.followY)
        } else {
            val bindings = CUBISM_POINTER_TRACKING_BINDINGS
            for (i in bindings.indices) {
                val id = trackingBindingIds[i]
                if (id in locked) continue
                val idx = indexByRaw[id.raw] ?: continue
                val binding = bindings[i]
                values[idx] = parameters[idx].default + x * binding.xScale + y * binding.yScale
            }
        }
    }
    for (i in parameters.indices) {
        val p = parameters[i]
        val v = values[i]
        values[i] = if (!v.isFinite()) p.default
            else if (p.repeat) MotionLoops.wrap(v, p.min, p.max)
            else v.coerceIn(p.min, p.max)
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
