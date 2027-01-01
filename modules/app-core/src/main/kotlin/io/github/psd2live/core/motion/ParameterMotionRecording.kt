/** Records time-stamped parameter changes into an editable linear-keyed MotionClip. */
package io.github.psd2live.core

import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import kotlin.math.roundToInt

/** Captures parameter changes against elapsed time, committing one editable clip when the take ends. */
class ParameterMotionRecording(parameters: List<Parameter>, private val fps: Int = 30) {
    private val definitions = parameters.associateBy { it.id }
    private val tracks = linkedMapOf<ParameterId, MutableMap<Int, Float>>()
    private var lastTime = 0f

    init {
        require(fps in 1..120) { "Recording FPS must be within 1..120" }
    }

    val maxDuration: Float get() = 4094f / fps

    /** Multiple operations in one frame are merged. A failed sample leaves the take untouched. */
    fun sample(time: Float, values: Map<ParameterId, Float>) {
        require(time in lastTime..maxDuration) { "Recording sample times must be ordered and within the take limit" }
        require((tracks.keys + values.keys).size <= 256) { "A recording may drive at most 256 parameters" }
        values.forEach { (id, value) ->
            val parameter = requireNotNull(definitions[id]) { "Missing recording parameter: ${id.raw}" }
            require(value in MotionLoops.keyLimits(parameter)) { "Recording value is out of range for ${id.raw}" }
        }
        val frame = (time.toDouble() * fps).roundToInt()
        for ((id, value) in values) tracks.getOrPut(id) { linkedMapOf() }[frame] = value
        lastTime = time
    }

    fun finish(id: String, name: String, duration: Float): MotionClip {
        require(duration > 0f && duration in lastTime..maxDuration) { "Recording duration must include the last sample and fit the take limit" }
        val curves = tracks.mapNotNull { (parameterId, frames) ->
            val default = definitions.getValue(parameterId).default
            val keys = arrayListOf(linearKey(0f, frames[0] ?: default))
            for ((frame, value) in frames) {
                if (value == keys.last().value) continue
                val before = (frame - 1).toFloat() / fps
                if (before > keys.last().time) keys += linearKey(before, keys.last().value)
                keys += linearKey(minOf(frame.toFloat() / fps, duration), value)
            }
            if (keys.size == 1 && keys[0].value == default) return@mapNotNull null
            if (duration - keys.last().time >= MotionClips.TIME_EPSILON) keys += linearKey(duration, keys.last().value)
            MotionCurve(parameterId.raw, keys)
        }
        require(curves.isNotEmpty()) { "The recording has no parameter changes" }
        return MotionClip(id, name, duration = duration, fps = fps.toFloat(), fadeIn = 0f, fadeOut = 0f, curves = curves)
    }
}

fun linearKey(time: Float, value: Float) = MotionKey(time, value, MotionInterpolation.LINEAR)
